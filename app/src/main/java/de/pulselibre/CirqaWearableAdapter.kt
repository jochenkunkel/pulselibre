package de.pulselibre

import android.bluetooth.BluetoothManager
import android.content.Context
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import de.pulselibre.wearable.cirqa.protocol.toGarminRealtimeReading
import de.pulselibre.wearable.cirqa.protocol.toWearableObservation
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableActivityState
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableFailure
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableMetadataValue
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport

/** Android boundary and CIRQA realtime adapter. Protocol decoding lives in `wearable-cirqa`. */
internal class CirqaWearableAdapter(private val context: Context) : WearableAdapter {
    override val id: String = "cirqa-garmin-ml"

    override fun supports(identity: WearableIdentity): Boolean = identity.id == CIRQA_DEVICE_ID

    override fun profile(identity: WearableIdentity): WearableProfile {
        require(supports(identity)) { "Unsupported wearable identity" }
        return WearableProfile(
            adapterId = id,
            transports = setOf(WearableTransport.BLE_GATT),
            capabilities = setOf(
                WearableCapability.LIVE_METRICS,
                WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL,
                WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA,
            ),
        )
    }

    override fun openSession(identity: WearableIdentity): WearableSession {
        require(supports(identity)) { "Unsupported wearable identity" }
        check(context.getSystemService(BluetoothManager::class.java)?.adapter != null) { "Bluetooth is unavailable" }
        return CirqaWearableSession(identity, profile(identity), context)
    }

    companion object {
        /** The only supported identity until discovery has a verified CIRQA classifier. */
        const val CIRQA_DEVICE_ID = "cirqa-primary"
    }
}

/** Adapts the existing, tested GATT state machine to the vendor-neutral lifecycle contract. */
internal class CirqaWearableSession(
    override val identity: WearableIdentity,
    override val profile: WearableProfile,
    private val context: Context,
) : WearableSession {
    private var link: CirqaMlHandshakeProbe? = null
    private var metadataProbe: DeviceMetadataProbe? = null
    var onBandActivity: ((Int) -> Unit)? = null

    override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
        check(link == null) { "CIRQA session already started" }
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: error("Bluetooth is unavailable")
        val current = CirqaMlHandshakeProbe(context, bluetoothAdapter)
        link = current
        current.onBandActivity = { code ->
            onBandActivity?.invoke(code)
            val state = if (code != BandActivityStore.NONE && code != BandActivityStore.READY) {
                WearableActivityState.ACTIVE
            } else WearableActivityState.INACTIVE
            listener.onEvent(WearableEvent.ActivityChanged(state, System.currentTimeMillis()))
        }
        current.onReading = { service, reading ->
            listener.onEvent(WearableEvent.Measurement(
                reading.toWearableObservation(service, System.currentTimeMillis()),
            ))
        }
        val callback: (String) -> Unit = { message ->
            if (message.startsWith("ML-Test: Verbinde")) listener.onEvent(WearableEvent.Status(message))
            else listener.onEvent(WearableEvent.SessionEnded(message))
        }
        when (mode) {
            WearableCollectionMode.FULL_RECORDING -> current.startContinuousAllMetrics(callback)
            WearableCollectionMode.VISIBLE_REALTIME -> current.startVisibleRealtime(callback)
            WearableCollectionMode.ACTIVITY_WATCH -> current.startActivityWatcher(callback)
            WearableCollectionMode.STOPPED -> error("Cannot start a stopped wearable session")
        }
    }

    override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
        check(link == null) { "CIRQA session already started" }
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: error("Bluetooth is unavailable")
        val current = CirqaMlHandshakeProbe(context, bluetoothAdapter)
        link = current
        current.onBandActivity = { code ->
            onBandActivity?.invoke(code)
            val state = if (code != BandActivityStore.NONE && code != BandActivityStore.READY) {
                WearableActivityState.ACTIVE
            } else WearableActivityState.INACTIVE
            listener.onEvent(WearableEvent.ActivityChanged(state, System.currentTimeMillis()))
        }
        current.startHistoricalDownload(
            userConfirmed = true,
            progress = { update ->
                listener.onEvent(WearableEvent.Progress(
                    operation = WearableOperation.HISTORICAL_SYNC,
                    completed = update.filesDone?.toLong(),
                    total = update.filesTotal?.toLong(),
                    stage = update.stage.name,
                ))
            },
        ) { message ->
            if (HistorySyncRetryPolicy.isProgressMessage(message)) listener.onEvent(WearableEvent.Status(message))
            else listener.onEvent(WearableEvent.SessionEnded(message))
        }
        return WearableOperationHandle { reason ->
            current.abort(reason ?: "Historical sync cancelled")
        }
    }

    override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle {
        check(link == null && metadataProbe == null) { "CIRQA session already owns Bluetooth" }
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (bluetoothAdapter == null) {
            listener.onEvent(WearableEvent.Failed(WearableOperation.METADATA_REFRESH,
                WearableFailure(WearableFailureKind.UNAVAILABLE, false, "Bluetooth is unavailable")))
            return WearableOperationHandle { _ -> }
        }
        val probe = DeviceMetadataProbe(context, bluetoothAdapter)
        metadataProbe = probe
        var finished = false
        probe.start { result ->
            finished = true
            metadataProbe = null
            listener.onEvent(WearableEvent.Metadata(result.values.map {
                WearableMetadataValue(it.fieldKey, it.valueText, it.unit, it.source, it.observedAtMs)
            }))
            listener.onEvent(WearableEvent.Status(result.summary))
            listener.onEvent(WearableEvent.Completed(WearableOperation.METADATA_REFRESH))
        }
        return WearableOperationHandle { reason ->
            if (!finished && metadataProbe === probe) {
                metadataProbe = null
                finished = true
                probe.close()
                listener.onEvent(WearableEvent.Failed(WearableOperation.METADATA_REFRESH,
                    WearableFailure(WearableFailureKind.CANCELLED, false, reason ?: "Metadata refresh cancelled")))
            }
        }
    }

    override fun requestEndActivity(): Boolean = link?.requestEndActivity() ?: false

    override fun close() {
        metadataProbe?.close()
        metadataProbe = null
        link?.close()
        link = null
    }

    override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
        metadataProbe?.close()
        metadataProbe = null
        val current = link
        if (current == null) onQuiescent() else current.closeWhenQuiescent {
            if (link === current) link = null
            onQuiescent()
        }
    }
}

/** App composition root for supported wearable adapters. */
internal object WearableAdapters {
    fun registry(context: Context): de.pulselibre.wearable.core.WearableAdapterRegistry =
        de.pulselibre.wearable.core.WearableAdapterRegistry(listOf(CirqaWearableAdapter(context)))
}

/** Compatibility bridge while the service's established local log and watchdog remain in the app module. */
internal class CirqaRecorderLink(private val session: WearableSession) : RecorderLink {
    override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null
    var onBandActivity: ((Int) -> Unit)? = null
    private var startResult: ((String) -> Unit)? = null

    override fun startContinuousAllMetrics(result: (String) -> Unit) = start(WearableCollectionMode.FULL_RECORDING, result)
    override fun startActivityWatcher(result: (String) -> Unit) = start(WearableCollectionMode.ACTIVITY_WATCH, result)
    override fun startVisibleRealtime(result: (String) -> Unit) = start(WearableCollectionMode.VISIBLE_REALTIME, result)
    override fun requestEndActivity(): Boolean = session.requestEndActivity()

    private fun start(mode: WearableCollectionMode, result: (String) -> Unit) {
        startResult = result
        (session as? CirqaWearableSession)?.onBandActivity = { onBandActivity?.invoke(it) }
        session.startCollection(mode, WearableEventListener { event ->
            when (event) {
                is WearableEvent.Measurement -> {
                    val decoded = event.observation.toGarminRealtimeReading() ?: return@WearableEventListener
                    onReading?.invoke(decoded.first, decoded.second)
                }
                is WearableEvent.ActivityChanged -> Unit // CIRQA raw status codes are bridged separately below.
                is WearableEvent.Metadata -> Unit // Metadata refresh is a separate operation, never a collection event.
                is WearableEvent.Failed -> startResult?.invoke(event.failure.safeMessage)
                is WearableEvent.SessionEnded -> startResult?.invoke(event.summary)
                is WearableEvent.Status -> startResult?.invoke(event.message)
                is WearableEvent.Completed, is WearableEvent.Progress -> Unit
            }
        })
    }

    override fun close() = session.close()
    override fun closeWhenQuiescent(onQuiescent: () -> Unit) = session.closeWhenQuiescent(onQuiescent)
}

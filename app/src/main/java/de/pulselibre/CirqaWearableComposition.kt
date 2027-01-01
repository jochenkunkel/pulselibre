package de.pulselibre

import android.bluetooth.BluetoothManager
import android.content.Context
import de.pulselibre.wearable.cirqa.android.CirqaWearableAdapter as CirqaAndroidWearableAdapter
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import de.pulselibre.wearable.cirqa.protocol.toGarminRealtimeReading
import de.pulselibre.wearable.cirqa.protocol.toWearableObservation
import de.pulselibre.wearable.core.WearableActivityState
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

/** Adapts the existing, tested GATT state machine to the vendor-neutral lifecycle contract. */
internal class CirqaWearableSession(
    override val identity: WearableIdentity,
    override val profile: WearableProfile,
    private val context: Context,
) : WearableSession {
    private var link: CirqaMlHandshakeProbe? = null
    private var metadataProbe: DeviceMetadataProbe? = null
    private var historyReservation: CirqaBleReservation? = null
    var onBandActivity: ((Int) -> Unit)? = null

    override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) {
        check(link == null) { "cannot reserve a started wearable session" }
        check(historyReservation == null) { "wearable session already has a transport reservation" }
        historyReservation = reservation
    }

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
                reading.toWearableObservation(service, System.currentTimeMillis(), identity.id),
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
        val reservation = checkNotNull(historyReservation) { "history sync requires an accepted transport reservation" }
        try {
            CirqaBleSessionGate.withReservation(reservation) {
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
            }
        } finally {
            historyReservation = null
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
        historyReservation?.let(CirqaBleSessionGate::releaseReservation)
        historyReservation = null
    }

    override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
        metadataProbe?.close()
        metadataProbe = null
        historyReservation?.let(CirqaBleSessionGate::releaseReservation)
        historyReservation = null
        val current = link
        if (current == null) onQuiescent() else current.closeWhenQuiescent {
            if (link === current) link = null
            onQuiescent()
        }
    }
}

/** App composition root for supported wearable adapters. */
internal object WearableAdapters {
    /** Test seam: MainActivity history behavior tests inject an isolated fake adapter; production leaves null. */
    @Volatile internal var registryFactoryForTest: ((Context) -> de.pulselibre.wearable.core.WearableAdapterRegistry)? = null

    fun registry(context: Context): de.pulselibre.wearable.core.WearableAdapterRegistry =
        registryFactoryForTest?.invoke(context) ?: de.pulselibre.wearable.core.WearableAdapterRegistry(
            listOf(
                CirqaAndroidWearableAdapter(context) { identity, profile ->
                    CirqaWearableSession(identity, profile, context)
                },
            ),
        )

    /** Productive session opener: every adapter session goes through the canonical integration layer. */
    fun openCanonicalSession(
        context: Context,
        identity: WearableIdentity,
        observer: ((CanonicalWearableWriteEvent) -> Unit)? = null,
        registry: de.pulselibre.wearable.core.WearableAdapterRegistry = registry(context),
    ): WearableSession? = WearableCanonicalRecorder(context).openSession(registry, identity, observer)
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
        when (session) {
            is CirqaWearableSession -> session.onBandActivity = { onBandActivity?.invoke(it) }
            is CanonicalWearableSession -> session.onBandActivity = { onBandActivity?.invoke(it) }
        }
        val forward = WearableEventListener { event ->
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
        }
        session.startCollection(mode, forward)
    }

    override fun close() = session.close()
    override fun closeWhenQuiescent(onQuiescent: () -> Unit) = session.closeWhenQuiescent(onQuiescent)
}

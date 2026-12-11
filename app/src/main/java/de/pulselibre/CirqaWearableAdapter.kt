package de.pulselibre

import android.bluetooth.BluetoothManager
import android.content.Context
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableActivityState
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport

/** Android boundary plus CIRQA protocol adapter. No CIRQA protocol types leave this file. */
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
            listener.onEvent(WearableEvent.Measurement(reading.toWearableObservation(service)))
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
        // Historical sync keeps its existing dedicated bounded flow until BT-06 migrates its storage contract.
        listener.onEvent(WearableEvent.Failed(
            WearableOperation.HISTORICAL_SYNC,
            de.pulselibre.wearable.core.WearableFailure(
                de.pulselibre.wearable.core.WearableFailureKind.UNAVAILABLE,
                retryable = false,
                safeMessage = "Historical sync is owned by the existing CIRQA sync flow",
            ),
        ))
        return WearableOperationHandle { }
    }

    override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle {
        listener.onEvent(WearableEvent.Failed(
            WearableOperation.METADATA_REFRESH,
            de.pulselibre.wearable.core.WearableFailure(
                de.pulselibre.wearable.core.WearableFailureKind.UNAVAILABLE,
                retryable = false,
                safeMessage = "Metadata refresh is owned by the existing CIRQA metadata flow",
            ),
        ))
        return WearableOperationHandle { }
    }

    override fun requestEndActivity(): Boolean = link?.requestEndActivity() ?: false

    override fun close() {
        link?.close()
        link = null
    }

    override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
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
                    val service = event.observation.metricId.substringAfterLast('.').toIntOrNull() ?: return@WearableEventListener
                    val reading = event.observation.toGarminReading() ?: return@WearableEventListener
                    onReading?.invoke(service, reading)
                }
                is WearableEvent.ActivityChanged -> Unit // CIRQA raw status codes are bridged separately below.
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

internal fun GarminRealtime.Reading.toWearableObservation(service: Int) =
    de.pulselibre.wearable.core.WearableObservation(
        metricId = "cirqa.service.$service",
        value = when (this) {
            is GarminRealtime.Reading.HeartRate -> de.pulselibre.wearable.core.WearableValue.Pair(bpm.toLong(), restingBpm?.toLong() ?: 0L)
            is GarminRealtime.Reading.Steps -> de.pulselibre.wearable.core.WearableValue.Pair(count, goal)
            is GarminRealtime.Reading.Calories -> de.pulselibre.wearable.core.WearableValue.Pair(total, active)
            is GarminRealtime.Reading.Intensity -> de.pulselibre.wearable.core.WearableValue.Pair(moderate.toLong(), vigorous.toLong())
            is GarminRealtime.Reading.Hrv -> de.pulselibre.wearable.core.WearableValue.Integer(rrMs.toLong())
            is GarminRealtime.Reading.Stress -> de.pulselibre.wearable.core.WearableValue.Integer(level.toLong())
            is GarminRealtime.Reading.SpO2 -> de.pulselibre.wearable.core.WearableValue.Integer(percent.toLong())
            is GarminRealtime.Reading.BodyBattery -> de.pulselibre.wearable.core.WearableValue.Integer(level.toLong())
            is GarminRealtime.Reading.Respiration -> de.pulselibre.wearable.core.WearableValue.Integer(breathsPerMinute.toLong())
        },
        unit = when (this) {
            is GarminRealtime.Reading.HeartRate -> "bpm"
            is GarminRealtime.Reading.Steps -> "steps"
            is GarminRealtime.Reading.Calories -> "kcal"
            is GarminRealtime.Reading.Intensity -> "minutes"
            is GarminRealtime.Reading.Hrv -> "ms"
            is GarminRealtime.Reading.Stress -> "level"
            is GarminRealtime.Reading.SpO2 -> "%"
            is GarminRealtime.Reading.BodyBattery -> "%"
            is GarminRealtime.Reading.Respiration -> "breaths/min"
        },
        measuredAtEpochMillis = null,
        receivedAtEpochMillis = System.currentTimeMillis(),
        provenance = de.pulselibre.wearable.core.WearableProvenance(
            deviceId = CirqaWearableAdapter.CIRQA_DEVICE_ID,
            protocolId = "garmin-realtime",
        ),
    )

internal fun de.pulselibre.wearable.core.WearableObservation.toGarminReading(): GarminRealtime.Reading? = when (metricId.substringAfterLast('.').toIntOrNull()) {
    GarminRealtime.HEART_RATE_SERVICE -> (value as? de.pulselibre.wearable.core.WearableValue.Pair)?.let {
        GarminRealtime.Reading.HeartRate(it.first.toInt(), it.second.toInt().takeIf { resting -> resting > 0 })
    }
    GarminRealtime.STEPS_SERVICE -> (value as? de.pulselibre.wearable.core.WearableValue.Pair)?.let { GarminRealtime.Reading.Steps(it.first, it.second) }
    GarminRealtime.CALORIES_SERVICE -> (value as? de.pulselibre.wearable.core.WearableValue.Pair)?.let { GarminRealtime.Reading.Calories(it.first, it.second) }
    GarminRealtime.INTENSITY_SERVICE -> (value as? de.pulselibre.wearable.core.WearableValue.Pair)?.let { GarminRealtime.Reading.Intensity(it.first.toInt(), it.second.toInt()) }
    GarminRealtime.HRV_SERVICE -> (value as? de.pulselibre.wearable.core.WearableValue.Integer)?.let { GarminRealtime.Reading.Hrv(it.value.toInt()) }
    GarminRealtime.STRESS_SERVICE -> (value as? de.pulselibre.wearable.core.WearableValue.Integer)?.let { GarminRealtime.Reading.Stress(it.value.toInt()) }
    GarminRealtime.SPO2_SERVICE -> (value as? de.pulselibre.wearable.core.WearableValue.Integer)?.let { GarminRealtime.Reading.SpO2(it.value.toInt()) }
    GarminRealtime.BODY_BATTERY_SERVICE -> (value as? de.pulselibre.wearable.core.WearableValue.Integer)?.let { GarminRealtime.Reading.BodyBattery(it.value.toInt()) }
    GarminRealtime.RESPIRATION_SERVICE -> (value as? de.pulselibre.wearable.core.WearableValue.Integer)?.let { GarminRealtime.Reading.Respiration(it.value.toInt()) }
    else -> null
}

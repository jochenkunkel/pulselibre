package de.pulselibre.wearable.virtual

import de.pulselibre.GenericObservationSourceKind
import de.pulselibre.wearable.core.WearableActivityState
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableDiscoveredDevice
import de.pulselibre.wearable.core.WearableDiscovery
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableFailure
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableMetadataValue
import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSessionCoordinator
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.util.concurrent.atomic.AtomicBoolean

/** Controlled logical clock for deterministic virtual-tracker tests; never reads wall time. */
class VirtualClock(startMs: Long = 1_800_000_000_000L) {
    var nowMs: Long = startMs
        private set

    fun now(): Long = nowMs

    fun advance(deltaMs: Long): Long {
        require(deltaMs >= 0) { "virtual clock cannot move backwards" }
        nowMs += deltaMs
        return nowMs
    }
}

/** One deterministic historical observation authored by a synthetic virtual tracker. */
data class VirtualObservationSample(
    val metricId: String,
    val value: WearableValue,
    val unit: String,
    val measuredAtMs: Long,
    val receivedAtMs: Long? = null,
    val sampleId: String? = null,
)

/** Synthetic capability assumption for one virtual device; never a claim about a real device protocol. */
data class VirtualDeviceSpec(
    val identity: WearableIdentity,
    val capabilities: Set<WearableCapability>,
    val liveMetrics: Set<String>,
    val historicalMetrics: Set<String>,
    val available: Boolean = true,
    val history: List<VirtualObservationSample> = emptyList(),
    val metadata: List<WearableMetadataValue> = emptyList(),
    val historyPageSize: Int = 2,
) {
    init {
        require(liveMetrics.all { it.isNotBlank() } && historicalMetrics.all { it.isNotBlank() })
        require(historyPageSize > 0)
    }
}

/**
 * Deterministic, vendor-neutral virtual tracker implementing the existing [WearableAdapter] and [WearableSession]
 * contracts plus the optional [WearableDiscovery] capability. It is clearly synthetic (`SYNTHETIC` transport,
 * `virtual-synthetic-*` IDs, no Garmin/CIRQA protocol imitation), uses a [VirtualClock], and never touches Android,
 * BLE, SQLite, preferences or network resources.
 */
class VirtualWearableAdapter(
    override val id: String = ADAPTER_ID,
    val protocolId: String = PROTOCOL_ID,
    private val clock: VirtualClock = VirtualClock(),
    private val specs: List<VirtualDeviceSpec> = defaultDevices(),
) : WearableAdapter, WearableDiscovery {
    private val byIdentity = specs.associateBy { it.identity.id }

    init {
        require(byIdentity.size == specs.size) { "Virtual device identities must be unique" }
        require(specs.all { it.identity.id.isNotBlank() && !it.identity.id.startsWith("cirqa") }) {
            "Virtual tracker identities must be clearly synthetic"
        }
    }

    fun clockNow(): Long = clock.now()

    fun spec(identity: WearableIdentity): VirtualDeviceSpec =
        byIdentity[identity.id] ?: error("Unsupported virtual device ${identity.id}")

    override fun supports(identity: WearableIdentity): Boolean = byIdentity.containsKey(identity.id)

    override fun profile(identity: WearableIdentity): WearableProfile {
        val spec = spec(identity)
        return WearableProfile(
            adapterId = id,
            transports = setOf(WearableTransport.SYNTHETIC),
            capabilities = spec.capabilities,
        )
    }

    override fun openSession(identity: WearableIdentity): WearableSession =
        VirtualWearableSession(this, spec(identity), profile(identity), clock)

    override fun discover(): List<WearableDiscoveredDevice> =
        specs.map { WearableDiscoveredDevice(it.identity, profile(it.identity), it.available) }

    companion object {
        const val ADAPTER_ID = "virtual-synthetic-adapter"
        const val PROTOCOL_ID = "virtual-synthetic-protocol"
        const val ALPHA_ID = "virtual-synthetic-alpha"
        const val BETA_ID = "virtual-synthetic-beta"
        const val BASE_MS = 1_800_000_000_000L

        /** Synthetic device A: heart rate, steps, sleep, history; no speed. */
        fun alphaSpec(available: Boolean = true): VirtualDeviceSpec {
            val history = buildList {
                for (i in 0..5) add(VirtualObservationSample(
                    "heart_rate", WearableValue.Integer(100L + i), "bpm", BASE_MS + i * 10_000L,
                    receivedAtMs = BASE_MS + i * 10_000L + 150L, sampleId = "alpha-hr-$i",
                ))
                add(VirtualObservationSample("steps", WearableValue.Integer(100L), "count", BASE_MS, sampleId = "alpha-steps-0"))
                add(VirtualObservationSample("steps", WearableValue.Integer(130L), "count", BASE_MS + 20_000L, sampleId = "alpha-steps-1"))
                // sleep_level uses the existing profile_code representation; virtual values only.
                add(VirtualObservationSample("sleep_level", WearableValue.Integer(1L), "profile_code", BASE_MS, sampleId = "alpha-sleep-0"))
                add(VirtualObservationSample("sleep_level", WearableValue.Integer(2L), "profile_code", BASE_MS + 30 * 60_000L, sampleId = "alpha-sleep-1"))
                add(VirtualObservationSample("sleep_level", WearableValue.Integer(3L), "profile_code", BASE_MS + 60 * 60_000L, sampleId = "alpha-sleep-2"))
            }
            return VirtualDeviceSpec(
                identity = WearableIdentity(ALPHA_ID, advertisedName = "Virtual Alpha (synthetic)", modelHint = "virtual-sim-a"),
                capabilities = setOf(
                    WearableCapability.LIVE_METRICS,
                    WearableCapability.HISTORICAL_SYNC,
                    WearableCapability.DEVICE_METADATA,
                    WearableCapability.ACTIVITY_DETECTION,
                    WearableCapability.ACTIVITY_CONTROL,
                ),
                liveMetrics = setOf("heart_rate", "steps"),
                historicalMetrics = setOf("heart_rate", "steps", "sleep_level"),
                available = available,
                history = history,
                metadata = listOf(
                    WearableMetadataValue("manufacturer", "Virtual Pulse (synthetic)", source = "VIRTUAL_SYNTHETIC", observedAtEpochMillis = BASE_MS),
                    WearableMetadataValue("model_number", "sim-a", source = "VIRTUAL_SYNTHETIC", observedAtEpochMillis = BASE_MS),
                    WearableMetadataValue("battery_level_percent", "87", "%", "VIRTUAL_SYNTHETIC", BASE_MS),
                ),
                historyPageSize = 3,
            )
        }

        /** Synthetic device B: heart rate and speed, live + historical, no steps/sleep/metadata capability. */
        fun betaSpec(available: Boolean = true): VirtualDeviceSpec {
            val history = buildList {
                for (i in 0..3) {
                    add(VirtualObservationSample(
                        "heart_rate", WearableValue.Integer(80L + i), "bpm", BASE_MS + i * 15_000L,
                        receivedAtMs = BASE_MS + i * 15_000L + 200L, sampleId = "beta-hr-$i",
                    ))
                    add(VirtualObservationSample(
                        "speed", WearableValue.Scalar(2.0 + i * 0.25), "m/s", BASE_MS + i * 15_000L,
                        receivedAtMs = BASE_MS + i * 15_000L + 250L, sampleId = "beta-speed-$i",
                    ))
                }
            }
            return VirtualDeviceSpec(
                identity = WearableIdentity(BETA_ID, advertisedName = "Virtual Beta (synthetic)", modelHint = "virtual-sim-b"),
                capabilities = setOf(
                    WearableCapability.LIVE_METRICS,
                    WearableCapability.HISTORICAL_SYNC,
                ),
                liveMetrics = setOf("heart_rate", "speed"),
                historicalMetrics = setOf("heart_rate", "speed"),
                available = available,
                history = history,
                metadata = emptyList(),
                historyPageSize = 2,
            )
        }

        fun defaultDevices(): List<VirtualDeviceSpec> = listOf(alphaSpec(), betaSpec())
    }
}

/** One virtual session with deterministic event emission and explicit synthetic disconnect/reconnect/cancel hooks. */
class VirtualWearableSession internal constructor(
    private val adapter: VirtualWearableAdapter,
    private val deviceSpec: VirtualDeviceSpec,
    override val profile: WearableProfile,
    private val clock: VirtualClock,
) : WearableSession {
    override val identity: WearableIdentity get() = deviceSpec.identity

    enum class Connection { CONNECTED, DISCONNECTED, CLOSED }

    private val stateLock = Any()
    @Volatile var connection: Connection = Connection.CONNECTED
        private set
    var connectionGeneration: Long = 1L
        private set
    private var reservation: WearableSessionCoordinator.Reservation? = null
    private var listener: WearableEventListener? = null
    private var collectionMode: WearableCollectionMode? = null
    private var closed = false
    private var closeRequested = false
    private var activeOperations = 0
    private val pendingQuiescent = ArrayList<() -> Unit>()
    private var activeHistory: HistoryOperation? = null
    private var lastHistoryEnded = 0L
    /** Deterministic test hook invoked after a history observation event is emitted (may block/cancel/disconnect). */
    @Volatile var onHistoryObservation: ((index: Int) -> Unit)? = null

    private inner class HistoryOperation(val listener: WearableEventListener) : WearableOperationHandle {
        var nextIndex: Int = 0
        var completed: Boolean = false
        var cancelled: Boolean = false
        override fun cancel(reason: String?) {
            cancelHistory(this, reason)
        }
    }

    private fun fail(listener: WearableEventListener, operation: WearableOperation, kind: WearableFailureKind, retryable: Boolean, message: String) {
        listener.onEvent(WearableEvent.Failed(operation, WearableFailure(kind, retryable, message)))
    }

    override fun bindTransportReservation(reservation: WearableSessionCoordinator.Reservation) {
        synchronized(stateLock) {
            check(!closed) { "Cannot bind a closed virtual session" }
            check(this.reservation == null) { "Virtual session already has a reservation" }
            check(activeOperations == 0) { "Cannot reserve a busy virtual session" }
            this.reservation = reservation
        }
    }

    override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
        synchronized(stateLock) {
            if (closed || connection != Connection.CONNECTED) {
                fail(listener, WearableOperation.FULL_RECORDING, WearableFailureKind.CONNECTION, true, "Virtual device is not connected")
                return
            }
            if (collectionMode != null) {
                fail(listener, WearableOperation.FULL_RECORDING, WearableFailureKind.UNAVAILABLE, false, "Virtual collection already started")
                return
            }
            if (mode == WearableCollectionMode.STOPPED) {
                fail(listener, WearableOperation.FULL_RECORDING, WearableFailureKind.UNAVAILABLE, false, "Cannot start stopped collection")
                return
            }
            if (WearableCapability.LIVE_METRICS !in profile.capabilities) {
                fail(listener, WearableOperation.FULL_RECORDING, WearableFailureKind.UNAVAILABLE, false, "Live metrics not supported")
                return
            }
            collectionMode = mode
            this.listener = listener
        }
        listener.onEvent(WearableEvent.Status("virtual_collection_started:${mode.name}"))
    }

    /** Emits one deterministic live observation when the device supports the metric and has a live listener. */
    fun emitLive(
        metricId: String,
        value: WearableValue,
        unit: String,
        measuredAtMs: Long? = null,
        receivedAtMs: Long = clock.now(),
    ): Boolean {
        if (receivedAtMs < 0L || (measuredAtMs != null && measuredAtMs < 0L)) return false
        if (measuredAtMs != null && measuredAtMs > receivedAtMs) return false
        val numericValid = when (value) {
            is WearableValue.Scalar -> value.value.isFinite()
            is WearableValue.Integer -> value.value >= 0L
            is WearableValue.Pair -> value.first >= 0L && value.second >= 0L
        }
        if (!numericValid) return false
        val activeListener: WearableEventListener
        synchronized(stateLock) {
            if (closed || connection != Connection.CONNECTED) return false
            activeListener = listener ?: return false
            if (collectionMode == null) return false
            if (metricId !in deviceSpec.liveMetrics) {
                fail(activeListener, WearableOperation.FULL_RECORDING, WearableFailureKind.UNAVAILABLE, false,
                    "Live metric not supported by synthetic device: $metricId")
                return false
            }
        }
        val observation = WearableObservation(
            metricId = metricId,
            value = value,
            unit = unit,
            measuredAtEpochMillis = measuredAtMs ?: receivedAtMs,
            receivedAtEpochMillis = receivedAtMs,
            provenance = WearableProvenance(
                deviceId = identity.id,
                protocolId = adapter.protocolId,
                decoderVersion = "virtual-1",
                sampleId = "live-${connectionGeneration}-${nextLiveSequence++}",
                vendor = "virtual-synthetic",
                sourceKind = GenericObservationSourceKind.LIVE,
                qualityCode = "UNATTESTED",
                timeBasis = "SYNTHETIC_CLOCK",
            ),
        )
        activeListener.onEvent(WearableEvent.Measurement(observation))
        return true
    }

    private var nextLiveSequence = 0L

    /** Simulates a controlled transport loss; no synthetic reconnect data is generated automatically. */
    fun loseConnection() {
        val activeListener: WearableEventListener?
        synchronized(stateLock) {
            if (closed || connection != Connection.CONNECTED) return
            connection = Connection.DISCONNECTED
            connectionGeneration++
            activeListener = listener
        }
        activeListener?.onEvent(WearableEvent.Failed(
            WearableOperation.FULL_RECORDING,
            WearableFailure(WearableFailureKind.CONNECTION, true, "synthetic connection lost"),
        ))
        activeListener?.onEvent(WearableEvent.SessionEnded("synthetic_connection_lost"))
    }

    /** Explicit controlled reconnect; history can be requested again after this call. */
    fun reconnect(): Boolean {
        synchronized(stateLock) {
            if (closed || connection == Connection.CONNECTED) return false
            connection = Connection.CONNECTED
            connectionGeneration++
        }
        listener?.onEvent(WearableEvent.Status("synthetic_reconnected"))
        return true
    }

    override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
        val operation = HistoryOperation(listener)
        synchronized(stateLock) {
            if (closed) {
                fail(listener, WearableOperation.HISTORICAL_SYNC, WearableFailureKind.CONNECTION, false, "Virtual session is closed")
                return operation
            }
            if (connection != Connection.CONNECTED) {
                fail(listener, WearableOperation.HISTORICAL_SYNC, WearableFailureKind.CONNECTION, true, "Virtual device is disconnected")
                return operation
            }
            if (WearableCapability.HISTORICAL_SYNC !in profile.capabilities) {
                fail(listener, WearableOperation.HISTORICAL_SYNC, WearableFailureKind.UNAVAILABLE, false, "Historical sync not supported")
                return operation
            }
            if (activeOperations > 0) {
                fail(listener, WearableOperation.HISTORICAL_SYNC, WearableFailureKind.UNAVAILABLE, false, "Virtual session is busy")
                return operation
            }
            activeOperations++
            activeHistory = operation
        }
        listener.onEvent(WearableEvent.Progress(WearableOperation.HISTORICAL_SYNC, 0, deviceSpec.history.size.toLong(), "STARTING"))
        return operation
    }

    /**
     * Advances the active history operation by one deterministic observation/page event. Test code controls timing;
     * cancellation, disconnect, close and restore barriers can be interleaved between steps without sleeping.
     * Returns true while the operation remains active after this step.
     */
    fun advanceHistory(): Boolean {
        val operation = activeHistory ?: return false
        if (operation.cancelled || operation.completed) return false
        if (closed || connection != Connection.CONNECTED) {
            fail(operation.listener, WearableOperation.HISTORICAL_SYNC, WearableFailureKind.CONNECTION, true,
                "synthetic connection lost during history")
            finishHistory(operation)
            return false
        }
        val samples = deviceSpec.history
        var index = operation.nextIndex
        while (index < samples.size && samples[index].metricId !in deviceSpec.historicalMetrics) index++
        if (index >= samples.size) {
            operation.completed = true
            operation.listener.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC))
            finishHistory(operation)
            return false
        }
        val sample = samples[index]
        operation.nextIndex = index + 1
        val observation = WearableObservation(
            metricId = sample.metricId,
            value = sample.value,
            unit = sample.unit,
            measuredAtEpochMillis = sample.measuredAtMs,
            receivedAtEpochMillis = sample.receivedAtMs ?: sample.measuredAtMs,
            provenance = WearableProvenance(
                deviceId = identity.id,
                protocolId = adapter.protocolId,
                decoderVersion = "virtual-1",
                sampleId = sample.sampleId,
                vendor = "virtual-synthetic",
                sourceKind = GenericObservationSourceKind.HISTORY,
                qualityCode = "UNATTESTED",
                timeBasis = "SYNTHETIC_CLOCK",
            ),
        )
        operation.listener.onEvent(WearableEvent.Measurement(observation))
        if (activeHistory !== operation) return false
        if ((index + 1) % deviceSpec.historyPageSize == 0 || index == samples.lastIndex) {
            operation.listener.onEvent(WearableEvent.Progress(
                WearableOperation.HISTORICAL_SYNC, (index + 1).toLong(), samples.size.toLong(), "TRANSFERRING"
            ))
        }
        if (activeHistory !== operation) return false
        onHistoryObservation?.invoke(index)
        return activeHistory === operation
    }

    /** Pumps the active history operation to completion or until the optional step limit is reached. */
    fun pumpHistory(maxSteps: Int = Int.MAX_VALUE) {
        require(maxSteps > 0)
        var steps = 0
        while (activeHistory != null && steps < maxSteps) {
            advanceHistory()
            steps++
        }
    }

    private fun cancelHistory(operation: HistoryOperation, reason: String?) {
        synchronized(stateLock) {
            if (activeHistory !== operation || operation.cancelled || operation.completed) return
            operation.cancelled = true
        }
        operation.listener.onEvent(WearableEvent.Failed(
            WearableOperation.HISTORICAL_SYNC,
            WearableFailure(WearableFailureKind.CANCELLED, false, reason ?: "History sync cancelled"),
        ))
        finishHistory(operation)
    }

    private fun finishHistory(operation: HistoryOperation) {
        val callbacks: List<() -> Unit>
        synchronized(stateLock) {
            if (activeHistory !== operation) return
            activeHistory = null
            operation.completed = true
            lastHistoryEnded = clock.now()
            activeOperations = (activeOperations - 1).coerceAtLeast(0)
            if (closeRequested && activeOperations == 0) {
                callbacks = pendingQuiescent.toList()
                pendingQuiescent.clear()
            } else callbacks = emptyList()
        }
        callbacks.forEach { it() }
    }

    override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle {
        synchronized(stateLock) {
            if (closed || connection != Connection.CONNECTED) {
                fail(listener, WearableOperation.METADATA_REFRESH, WearableFailureKind.CONNECTION, true, "Virtual device is not connected")
                return WearableOperationHandle { _ -> }
            }
            if (WearableCapability.DEVICE_METADATA !in profile.capabilities) {
                fail(listener, WearableOperation.METADATA_REFRESH, WearableFailureKind.UNAVAILABLE, false, "Device metadata not supported")
                return WearableOperationHandle { _ -> }
            }
            if (deviceSpec.metadata.isEmpty()) {
                fail(listener, WearableOperation.METADATA_REFRESH, WearableFailureKind.UNAVAILABLE, false, "No synthetic metadata available")
                return WearableOperationHandle { _ -> }
            }
            activeOperations++
        }
        try {
            val finished = AtomicBoolean(false)
            val result = WearableOperationHandle { reason ->
                if (finished.compareAndSet(false, true)) {
                    fail(listener, WearableOperation.METADATA_REFRESH, WearableFailureKind.CANCELLED, false, reason ?: "Metadata refresh cancelled")
                }
            }
            if (!finished.get()) {
                listener.onEvent(WearableEvent.Metadata(deviceSpec.metadata))
                listener.onEvent(WearableEvent.Completed(WearableOperation.METADATA_REFRESH))
                finished.set(true)
            }
            return result
        } finally {
            finishOperation()
        }
    }

    override fun requestEndActivity(): Boolean {
        val activeListener: WearableEventListener?
        synchronized(stateLock) {
            if (closed || connection != Connection.CONNECTED) return false
            if (WearableCapability.ACTIVITY_CONTROL !in profile.capabilities) return false
            activeListener = listener
        }
        activeListener?.onEvent(WearableEvent.ActivityChanged(WearableActivityState.INACTIVE, clock.now()))
        return true
    }

    private fun finishOperation() {
        val callbacks: List<() -> Unit>
        synchronized(stateLock) {
            activeOperations = (activeOperations - 1).coerceAtLeast(0)
            activeHistory = null
            if (closeRequested && activeOperations == 0) {
                callbacks = pendingQuiescent.toList()
                pendingQuiescent.clear()
            } else callbacks = emptyList()
        }
        callbacks.forEach { it() }
    }

    override fun close() {
        closeInternal(onQuiescent = null, immediateCallback = false)
    }

    override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
        closeInternal(onQuiescent = onQuiescent, immediateCallback = true)
    }

    private fun closeInternal(onQuiescent: (() -> Unit)?, immediateCallback: Boolean) {
        val toInvoke = ArrayList<() -> Unit>()
        val historyToCancel: HistoryOperation?
        val reservationToRelease: WearableSessionCoordinator.Reservation?
        synchronized(stateLock) {
            if (!closed) {
                closed = true
                closeRequested = true
                connection = Connection.CLOSED
                listener = null
                historyToCancel = activeHistory
            } else {
                historyToCancel = null
            }
            if (onQuiescent != null) pendingQuiescent += onQuiescent
            if (activeOperations == 0) {
                toInvoke += pendingQuiescent
                pendingQuiescent.clear()
            }
            reservationToRelease = reservation
            reservation = null
        }
        historyToCancel?.cancel("virtual session closed")
        reservationToRelease?.let(WearableSessionCoordinator::releaseReservation)
        toInvoke.forEach { it() }
        if (!immediateCallback) Unit
    }
}

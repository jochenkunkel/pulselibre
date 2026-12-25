package de.pulselibre

import android.content.Context
import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableFailure
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableSession
import de.pulselibre.wearable.core.WearableSyncReason
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** Typed outcome emitted by the productive canonical wearable integration (never a fabricated persistence claim). */
internal sealed interface CanonicalWearableWriteEvent {
    data class Live(
        val record: CanonicalObservationRecord,
        val outcome: CanonicalObservationWriteOutcome,
    ) : CanonicalWearableWriteEvent

    data class History(
        val report: CanonicalObservationWriteReport,
        val records: List<CanonicalObservationRecord>,
    ) : CanonicalWearableWriteEvent

    data class Skipped(val metricId: String, val reason: String) : CanonicalWearableWriteEvent
}

private enum class HistoryState { COLLECTING, COMMITTING, TERMINATED }

/** Pure admission result for one adapter measurement before any storage call. */
private sealed interface CanonicalDecision {
    data class Admitted(val record: CanonicalObservationRecord) : CanonicalDecision
    data class Skipped(
        val metricId: String,
        val reason: String,
        /** Expected legacy CIRQA live marker: skipped without being counted as an invalid generic observation. */
        val expectedCirqaMarker: Boolean = false,
    ) : CanonicalDecision
}

/**
 * Productive vendor-neutral wearable→canonical storage integration.
 *
 * - Live measurements from any [WearableSession] are validated through [MeasurementAnalysisContract] and written
 *   one record at a time through [CanonicalObservationLiveWritePort] (single autocommit confirmation).
 * - History measurements are collected in a bounded buffer for the active sync operation and written atomically
 *   through [CanonicalObservationHistoryWritePort] only when the adapter reports HISTORICAL_SYNC completion;
 *   cancellation before commit, overflow, connection failure or an adapter terminal event discards the pending
 *   batch without a partial commit. A commit that has already begun reports its actual persisted/rolled-back/
 *   uncertain outcome, never an invented rollback confirmation.
 * - Storage failures and typed non-committed outcomes are recorded through [WearableCanonicalDiagnostics]
 *   independently of the optional observer; expected CIRQA `cirqa.service.*` markers are skipped without being
 *   reported as storage failures. Observer callbacks never run under internal locks and an observer exception
 *   cannot alter storage state or break the adapter event stream.
 * - Unsupported or vendor-specific non-catalog metrics (for example the legacy CIRQA `cirqa.service.*` realtime
 *   markers or Pair values) are explicitly skipped, so the existing CIRQA recorder/FIT paths stay unchanged and are
 *   never silently rewritten by this layer.
 *
 * No extra lock is held across store calls: canonical writes keep the existing WriteGate/store lock order.
 */
internal class WearableCanonicalRecorder(
    private val context: Context,
    livePort: CanonicalObservationLiveWritePort? = null,
    historyPort: CanonicalObservationHistoryWritePort? = null,
    private val maxHistoryRecords: Int = MAX_HISTORY_RECORDS,
) : Closeable {
    private val contextRef: Context = context.applicationContext
    private val closeLock = Any()
    private val ownsDefaultLive = livePort == null
    private val ownsDefaultHistory = historyPort == null
    @Volatile private var livePort: CanonicalObservationLiveWritePort =
        livePort ?: DatabaseCanonicalObservationStore(context)
    @Volatile private var historyPort: CanonicalObservationHistoryWritePort =
        historyPort ?: DatabaseCanonicalObservationStore(context)
    private var activeSessions = 0
    private var closed = false
    private var closeFailure: Throwable? = null

    init {
        require(maxHistoryRecords > 0) { "maxHistoryRecords must be positive" }
    }

    /** Closes the lifecycle-owned canonical stores; live and history owners are independent and closed once each. */
    override fun close() {
        synchronized(closeLock) { closeOwnedPortsLocked() }
    }

    private fun ensureReusableLocked() {
        closeFailure?.let { throw IllegalStateException("canonical recorder close failed", it) }
        if (!closed) return
        if (ownsDefaultLive) livePort = DatabaseCanonicalObservationStore(context)
        if (ownsDefaultHistory) historyPort = DatabaseCanonicalObservationStore(context)
        closed = false
    }

    /** Closes lifecycle-owned ports once; a failed close is retained fail-closed and never silently reset. */
    private fun closeOwnedPortsLocked() {
        if (closed) {
            closeFailure?.let { throw it }
            return
        }
        var failure: Throwable? = null
        val live = livePort as? Closeable
        val history = historyPort as? Closeable
        if (live != null && live !== history) {
            try { live.close() } catch (t: Throwable) { failure = t }
        }
        if (history != null) {
            try {
                history.close()
            } catch (t: Throwable) {
                if (failure == null) failure = t else failure.addSuppressed(t)
            }
        }
        closed = true
        if (failure != null) {
            closeFailure = failure
            throw failure
        }
    }

    private fun acquireSession() {
        synchronized(closeLock) {
            ensureReusableLocked()
            activeSessions++
        }
    }

    /** Called once per closed session; closes shared default stores only after the last active session ends. */
    internal fun releaseSession() {
        synchronized(closeLock) {
            if (activeSessions > 0) activeSessions--
            if (activeSessions == 0) closeOwnedPortsLocked()
        }
    }

    fun openSession(
        registry: WearableAdapterRegistry,
        identity: WearableIdentity,
        observer: ((CanonicalWearableWriteEvent) -> Unit)? = null,
    ): CanonicalWearableSession? {
        val adapter = registry.adapterFor(identity) ?: return null
        val session = try {
            adapter.openSession(identity)
        } catch (_: Exception) {
            return null
        }
        try {
            acquireSession()
        } catch (t: Throwable) {
            try { session.close() } catch (_: Throwable) {}
            throw t
        }
        return CanonicalWearableSession(session, this, observer)
    }

    fun liveListener(
        forward: WearableEventListener,
        observer: ((CanonicalWearableWriteEvent) -> Unit)? = null,
    ): WearableEventListener = WearableEventListener { event ->
        if (event is WearableEvent.Measurement) {
            try {
                recordLive(event.observation, observer)
            } catch (failure: Exception) {
                WearableCanonicalDiagnostics.recordLiveException(contextRef, failure.javaClass.simpleName)
                notifyObserver(observer, CanonicalWearableWriteEvent.Skipped(event.observation.metricId,
                    "integration_exception_${failure.javaClass.simpleName}"))
            }
        }
        forward.onEvent(event)
    }

    fun syncHistory(
        session: WearableSession,
        reason: WearableSyncReason,
        forward: WearableEventListener,
        observer: ((CanonicalWearableWriteEvent) -> Unit)? = null,
    ): WearableOperationHandle = HistorySession(session, forward, observer).also { it.start(reason) }

    private fun recordLive(
        observation: de.pulselibre.wearable.core.WearableObservation,
        observer: ((CanonicalWearableWriteEvent) -> Unit)?,
    ) {
        when (val decision = canonicalDecision(observation)) {
            is CanonicalDecision.Skipped -> {
                // Expected legacy CIRQA markers are not storage/invalid errors; real rejected generic
                // observations are diagnosed without requiring an optional observer.
                if (!decision.expectedCirqaMarker) {
                    WearableCanonicalDiagnostics.recordLiveSkipped(contextRef, decision.reason)
                }
                notifyObserver(observer, CanonicalWearableWriteEvent.Skipped(decision.metricId, decision.reason))
            }
            is CanonicalDecision.Admitted -> {
                val record = decision.record
                val outcome = livePort.appendOne(record)
                WearableCanonicalDiagnostics.recordLiveOutcome(contextRef, outcome)
                notifyObserver(observer, CanonicalWearableWriteEvent.Live(record, outcome))
            }
        }
    }

    /** Fixed, text-free reason for conversion failures before any canonical record exists. */
    private fun conversionRejection(observation: de.pulselibre.wearable.core.WearableObservation): String? {
        val provenance = observation.provenance
        if (provenance.deviceId.isBlank()) return "INVALID_DEVICE"
        if (observation.metricId.isBlank()) return "INVALID_METRIC"
        if (observation.unit.isBlank()) return "INVALID_UNIT"
        if (observation.receivedAtEpochMillis < 0L) return "INVALID_RECEIVED_TIME"
        val measured = observation.measuredAtEpochMillis
        if (measured == null) return "MISSING_TIME_BASIS"
        if (measured < 0L) return "INVALID_TIME"
        return when (val value = observation.value) {
            is de.pulselibre.wearable.core.WearableValue.Pair -> "UNSUPPORTED_VALUE"
            is de.pulselibre.wearable.core.WearableValue.Scalar -> if (!value.value.isFinite()) "NON_FINITE" else null
            is de.pulselibre.wearable.core.WearableValue.Integer -> null
        }
    }

    /** Only explicit, contract-admitted canonical metrics with honest generic provenance enter canonical storage. */
    private fun canonicalDecision(observation: de.pulselibre.wearable.core.WearableObservation): CanonicalDecision {
        if (observation.metricId.startsWith("cirqa.service.")) {
            return CanonicalDecision.Skipped(observation.metricId, "UNKNOWN_METRIC", expectedCirqaMarker = true)
        }
        conversionRejection(observation)?.let { reason ->
            return CanonicalDecision.Skipped(observation.metricId, reason)
        }
        val record = observation.toCanonicalObservationRecord()
            ?: return CanonicalDecision.Skipped(observation.metricId, "UNSUPPORTED_VALUE")
        val assessment = MeasurementAnalysisContract.assessObservation(
            rawMetric = record.metric,
            rawUnit = record.unit,
            rawValue = record.value,
            measuredAtEpochMillis = record.measuredAtEpochMillis,
            qualityCode = record.provenance?.qualityCode,
            source = null,
            use = MetricCatalog.Use.SCIENCE_ANALYSIS,
        )
        if (!assessment.admitted) {
            return CanonicalDecision.Skipped(record.metric, assessment.rejection?.name ?: "OTHER")
        }
        return CanonicalDecision.Admitted(record)
    }

    /** Observer exceptions are isolated from storage/session state and never propagate into the adapter stream. */
    private fun notifyObserver(observer: ((CanonicalWearableWriteEvent) -> Unit)?, event: CanonicalWearableWriteEvent) {
        if (observer == null) return
        try { observer.invoke(event) } catch (_: Exception) { }
    }

    private fun notifyForward(listener: WearableEventListener, event: WearableEvent) {
        try { listener.onEvent(event) } catch (_: Exception) { }
    }

    private inner class HistorySession(
        private val session: WearableSession,
        private val forward: WearableEventListener,
        private val observer: ((CanonicalWearableWriteEvent) -> Unit)?,
    ) : WearableOperationHandle {
        private val lock = Any()
        private var records = ArrayList<CanonicalObservationRecord>()
        private var state = HistoryState.COLLECTING
        private var handle: WearableOperationHandle? = null
        private var cancelRequested = false
        private var terminalForwarded = false

        private fun claimTerminalForwardLocked(): Boolean {
            if (terminalForwarded) return false
            terminalForwarded = true
            return true
        }

        fun start(reason: WearableSyncReason) {
            val listener = WearableEventListener { event -> onEvent(event) }
            val opened = try {
                session.syncHistory(reason, listener)
            } catch (failure: Exception) {
                var discarded = 0
                val shouldReport = synchronized(lock) {
                    if (state == HistoryState.COLLECTING) {
                        discarded = records.size
                        state = HistoryState.TERMINATED
                        records.clear()
                        claimTerminalForwardLocked()
                    } else false
                }
                if (shouldReport) {
                    WearableCanonicalDiagnostics.recordHistoryFailure(contextRef, "history_start_exception",
                        failure.javaClass.simpleName)
                    if (discarded > 0) WearableCanonicalDiagnostics.recordHistoryPendingDiscarded(contextRef, discarded)
                    notifyForward(forward, WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                        WearableFailure(WearableFailureKind.PROTOCOL, false, "canonical_history_start_failed_${failure.javaClass.simpleName}")))
                }
                return
            }
            var cancelNow = false
            synchronized(lock) {
                handle = opened
                if (cancelRequested && state == HistoryState.TERMINATED) cancelNow = true
            }
            if (cancelNow) try { opened.cancel("canonical_history_cancelled") } catch (_: Exception) { }
        }

        private fun onEvent(event: WearableEvent) {
            when (event) {
                is WearableEvent.Measurement -> onMeasurement(event)
                is WearableEvent.Completed -> {
                    if (event.operation == WearableOperation.HISTORICAL_SYNC) completeHistory(event)
                    else notifyForward(forward, event)
                }
                is WearableEvent.Failed -> {
                    if (event.operation == WearableOperation.HISTORICAL_SYNC) onFailed(event)
                    else notifyForward(forward, event)
                }
                is WearableEvent.SessionEnded -> onSessionEnded(event)
                else -> notifyForward(forward, event)
            }
        }

        private fun onMeasurement(event: WearableEvent.Measurement) {
            val decision = canonicalDecision(event.observation)
            if (decision is CanonicalDecision.Skipped) {
                if (!decision.expectedCirqaMarker) {
                    WearableCanonicalDiagnostics.recordHistorySkipped(contextRef, decision.reason)
                }
                notifyObserver(observer, CanonicalWearableWriteEvent.Skipped(decision.metricId, decision.reason))
                return
            }
            val record = (decision as CanonicalDecision.Admitted).record
            var overflowed = false
            var discardedOnOverflow = 0
            var handleToCancel: WearableOperationHandle? = null
            var terminalToSend: WearableEvent.Failed? = null
            synchronized(lock) {
                when (state) {
                    HistoryState.COLLECTING -> {
                        if (records.size >= maxHistoryRecords) {
                            discardedOnOverflow = records.size
                            state = HistoryState.TERMINATED
                            records.clear()
                            cancelRequested = true
                            overflowed = true
                            handleToCancel = handle
                            terminalToSend = if (claimTerminalForwardLocked()) {
                                WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC, WearableFailure(
                                    WearableFailureKind.PROTOCOL, false, "canonical_history_buffer_limit_exceeded",
                                ))
                            } else null
                        } else {
                            records.add(record)
                            terminalToSend = null
                        }
                    }
                    HistoryState.COMMITTING, HistoryState.TERMINATED -> terminalToSend = null
                }
            }
            if (overflowed) {
                WearableCanonicalDiagnostics.recordHistoryFailure(contextRef, "history_buffer_limit", null)
                WearableCanonicalDiagnostics.recordHistoryPendingDiscarded(contextRef, discardedOnOverflow)
                try { handleToCancel?.cancel("canonical_history_buffer_limit_exceeded") } catch (_: Exception) { }
                if (terminalToSend != null) notifyForward(forward, terminalToSend)
            }
        }

        private fun completeHistory(completed: WearableEvent.Completed) {
            val pending: List<CanonicalObservationRecord>
            synchronized(lock) {
                if (state != HistoryState.COLLECTING) return
                state = HistoryState.COMMITTING
                // Swap the buffer instead of copying a large pending list; no writer can append in COMMITTING.
                pending = records
                records = ArrayList()
            }
            if (pending.isEmpty()) {
                val send = synchronized(lock) {
                    state = HistoryState.TERMINATED
                    claimTerminalForwardLocked()
                }
                if (send) notifyForward(forward, completed)
                return
            }
            val report = try {
                historyPort.appendAtomic(pending, cancelled = { synchronized(lock) { cancelRequested } })
            } catch (failure: Exception) {
                val send = synchronized(lock) {
                    state = HistoryState.TERMINATED
                    claimTerminalForwardLocked()
                }
                WearableCanonicalDiagnostics.recordHistoryFailure(contextRef, "history_storage_failure",
                    failure.javaClass.simpleName)
                WearableCanonicalDiagnostics.recordHistoryPendingDiscarded(contextRef, pending.size)
                if (send) notifyForward(forward, WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                    WearableFailure(WearableFailureKind.STORAGE, false,
                        "canonical_history_import_failed_${failure.javaClass.simpleName}")))
                return
            }
            val cancelledAtResult = synchronized(lock) {
                state = HistoryState.TERMINATED
                cancelRequested
            }
            WearableCanonicalDiagnostics.recordHistoryReport(contextRef, report)
            notifyObserver(observer, CanonicalWearableWriteEvent.History(report, pending))
            val send = synchronized(lock) { claimTerminalForwardLocked() }
            if (report.committed) {
                if (send) notifyForward(forward, completed)
            } else if (send) {
                val cancelled = report.cancelled ||
                    (cancelledAtResult && report.persistenceUncertainCount == 0 &&
                        report.storageFailureCount == 0 && report.conflictCount == 0 && report.invalidCount == 0)
                notifyForward(forward, WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC, WearableFailure(
                    if (cancelled) WearableFailureKind.CANCELLED else WearableFailureKind.STORAGE,
                    false,
                    if (cancelled) "canonical_history_import_cancelled" else "canonical_history_import_not_committed",
                )))
            }
        }

        private fun onFailed(event: WearableEvent.Failed) {
            var discarded = 0
            val send = synchronized(lock) {
                if (state == HistoryState.COLLECTING) {
                    discarded = records.size
                    state = HistoryState.TERMINATED
                    records.clear()
                    claimTerminalForwardLocked()
                } else false
            }
            if (send) {
                WearableCanonicalDiagnostics.recordHistoryFailure(contextRef, "history_adapter_failed",
                    event.failure.kind.name)
                if (discarded > 0) WearableCanonicalDiagnostics.recordHistoryPendingDiscarded(contextRef, discarded)
                notifyForward(forward, event)
            }
        }

        private fun onSessionEnded(event: WearableEvent.SessionEnded) {
            var discarded = 0
            val send: Boolean
            synchronized(lock) {
                if (state == HistoryState.COLLECTING) {
                    discarded = records.size
                    state = HistoryState.TERMINATED
                    records.clear()
                    send = claimTerminalForwardLocked()
                } else {
                    // During COMMITTING the completed SQLite outcome is authoritative; terminal summaries are not
                    // duplicated. After termination no second terminal event is forwarded.
                    send = false
                }
            }
            if (send) {
                if (discarded > 0) {
                    WearableCanonicalDiagnostics.recordHistoryFailure(contextRef, "history_session_ended", null)
                    WearableCanonicalDiagnostics.recordHistoryPendingDiscarded(contextRef, discarded)
                }
                notifyForward(forward, event)
            }
        }

        override fun cancel(reason: String?) {
            var cancelHandle: WearableOperationHandle? = null
            var sendCancelled = false
            var discarded = 0
            synchronized(lock) {
                when (state) {
                    HistoryState.COLLECTING -> {
                        discarded = records.size
                        state = HistoryState.TERMINATED
                        records.clear()
                        cancelRequested = true
                        cancelHandle = handle
                        sendCancelled = claimTerminalForwardLocked()
                    }
                    HistoryState.COMMITTING -> {
                        // Commit already started: actual report decides; cancellation is passed into the atomic store.
                        cancelRequested = true
                        cancelHandle = handle
                    }
                    HistoryState.TERMINATED -> {
                        cancelRequested = true
                    }
                }
            }
            val adapterHandle = cancelHandle
            if (adapterHandle != null) {
                try { adapterHandle.cancel(reason ?: "canonical_history_cancelled") } catch (_: Exception) { }
            }
            if (sendCancelled) {
                WearableCanonicalDiagnostics.recordHistoryFailure(contextRef, "history_cancelled", null)
                if (discarded > 0) WearableCanonicalDiagnostics.recordHistoryPendingDiscarded(contextRef, discarded)
                notifyForward(forward, WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                    WearableFailure(WearableFailureKind.CANCELLED, false, "canonical_history_import_cancelled")))
            }
        }
    }

    companion object {
        /** Aligned with CanonicalDeviceObservationReader.maxRows default and below FitHistoryTypedPager's 150k cap. */
        const val MAX_HISTORY_RECORDS = 100_000
    }
}

private fun Exception.safeMessageOrClass(): String = message?.take(120) ?: javaClass.simpleName

/** Session wrapper keeping the single adapter session lifecycle while attaching canonical live/history ingress. */
internal class CanonicalWearableSession(
    private val delegate: WearableSession,
    private val recorder: WearableCanonicalRecorder,
    private val observer: ((CanonicalWearableWriteEvent) -> Unit)? = null,
) : WearableSession {
    override val identity: WearableIdentity get() = delegate.identity
    override val profile: WearableProfile get() = delegate.profile
    private val historyLock = Any()
    private var activeHistory: WearableOperationHandle? = null

    /** Preserves the existing CIRQA activity bridge for production callers through the wrapper. */
    var onBandActivity: ((Int) -> Unit)?
        get() = (delegate as? CirqaWearableSession)?.onBandActivity
        set(value) { (delegate as? CirqaWearableSession)?.onBandActivity = value }

    override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) =
        delegate.bindTransportReservation(reservation)

    override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
        val required = when (mode) {
            WearableCollectionMode.FULL_RECORDING, WearableCollectionMode.VISIBLE_REALTIME -> WearableCapability.LIVE_METRICS
            WearableCollectionMode.ACTIVITY_WATCH -> WearableCapability.ACTIVITY_DETECTION
            WearableCollectionMode.STOPPED -> null
        }
        if (required != null && required !in profile.capabilities) {
            val op = when (mode) {
                WearableCollectionMode.FULL_RECORDING -> WearableOperation.FULL_RECORDING
                WearableCollectionMode.VISIBLE_REALTIME -> WearableOperation.VISIBLE_REALTIME
                WearableCollectionMode.ACTIVITY_WATCH -> WearableOperation.ACTIVITY_WATCH
                WearableCollectionMode.STOPPED -> WearableOperation.FULL_RECORDING
            }
            listener.onEvent(WearableEvent.Failed(op, WearableFailure(
                WearableFailureKind.UNAVAILABLE, false, "Required wearable capability missing: ${required.name}",
            )))
            return
        }
        delegate.startCollection(mode, recorder.liveListener(listener, observer))
    }

    override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
        if (WearableCapability.HISTORICAL_SYNC !in profile.capabilities) {
            listener.onEvent(WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC, WearableFailure(
                WearableFailureKind.UNAVAILABLE, false, "Required wearable capability missing: HISTORICAL_SYNC",
            )))
            return WearableOperationHandle { }
        }
        val handle = recorder.syncHistory(delegate, reason, listener, observer)
        synchronized(historyLock) { activeHistory = handle }
        return object : WearableOperationHandle {
            override fun cancel(reason: String?) {
                synchronized(historyLock) { if (activeHistory === handle) activeHistory = null }
                handle.cancel(reason)
            }
        }
    }

    override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle {
        if (WearableCapability.DEVICE_METADATA !in profile.capabilities) {
            listener.onEvent(WearableEvent.Failed(WearableOperation.METADATA_REFRESH, WearableFailure(
                WearableFailureKind.UNAVAILABLE, false, "Required wearable capability missing: DEVICE_METADATA",
            )))
            return WearableOperationHandle { }
        }
        return delegate.refreshMetadata(listener)
    }

    override fun requestEndActivity(): Boolean =
        if (WearableCapability.ACTIVITY_CONTROL in profile.capabilities) delegate.requestEndActivity() else false

    private fun takeActiveHistory(): WearableOperationHandle? = synchronized(historyLock) {
        val current = activeHistory
        activeHistory = null
        current
    }

    private val releaseOnce = AtomicBoolean(false)

    private fun releaseRecorderOnce() {
        if (releaseOnce.compareAndSet(false, true)) recorder.releaseSession()
    }

    override fun close() {
        // Cancel callbacks/listeners always run outside historyLock; release the recorder owner once even when
        // the adapter close fails, so no lazy helper remains open after the last session is gone.
        takeActiveHistory()?.cancel("session_closed")
        try {
            delegate.close()
        } finally {
            releaseRecorderOnce()
        }
    }

    override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
        takeActiveHistory()?.cancel("session_closed")
        delegate.closeWhenQuiescent {
            try {
                releaseRecorderOnce()
            } finally {
                onQuiescent()
            }
        }
    }

    internal val underlying: WearableSession get() = delegate
}

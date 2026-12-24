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

/**
 * Productive vendor-neutral wearable→canonical storage integration.
 *
 * - Live measurements from any [WearableSession] are validated through [MeasurementAnalysisContract] and written
 *   one record at a time through [CanonicalObservationLiveWritePort] (single autocommit confirmation).
 * - History measurements are collected for the active sync operation and written atomically through
 *   [CanonicalObservationHistoryWritePort] only when the adapter reports HISTORICAL_SYNC completion; cancellation,
 *   connection failure or an adapter terminal event discards the pending batch without a partial commit.
 * - Unsupported or vendor-specific non-catalog metrics (for example the legacy CIRQA `cirqa.service.*` realtime
 *   markers or Pair values) are explicitly skipped, so the existing CIRQA recorder/FIT paths stay unchanged and are
 *   never silently rewritten by this layer.
 *
 * No extra lock is held across store calls: canonical writes keep the existing WriteGate/store lock order.
 */
internal class WearableCanonicalRecorder(
    context: Context,
    private val livePort: CanonicalObservationLiveWritePort = DatabaseCanonicalObservationStore(context),
    private val historyPort: CanonicalObservationHistoryWritePort = DatabaseCanonicalObservationStore(context),
) {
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
                // Canonical integration must never hide the adapter event or kill the established recorder path.
                observer?.invoke(CanonicalWearableWriteEvent.Skipped(event.observation.metricId,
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
        val record = canonicalRecord(observation, observer) ?: return
        val outcome = livePort.appendOne(record)
        observer?.invoke(CanonicalWearableWriteEvent.Live(record, outcome))
    }

    /** Only explicit, contract-admitted canonical metrics with honest generic provenance enter canonical storage. */
    private fun canonicalRecord(
        observation: de.pulselibre.wearable.core.WearableObservation,
        observer: ((CanonicalWearableWriteEvent) -> Unit)?,
    ): CanonicalObservationRecord? {
        // Legacy CIRQA realtime service markers are vendor-specific JSON payloads, not admitted canonical metrics.
        if (observation.metricId.startsWith("cirqa.service.")) {
            observer?.invoke(CanonicalWearableWriteEvent.Skipped(observation.metricId, "UNKNOWN_METRIC"))
            return null
        }
        val record = observation.toCanonicalObservationRecord()
        if (record == null) {
            observer?.invoke(CanonicalWearableWriteEvent.Skipped(observation.metricId, "unsupported_value"))
            return null
        }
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
            observer?.invoke(CanonicalWearableWriteEvent.Skipped(record.metric,
                assessment.rejection?.name ?: "rejected"))
            return null
        }
        return record
    }

    private inner class HistorySession(
        private val session: WearableSession,
        private val forward: WearableEventListener,
        private val observer: ((CanonicalWearableWriteEvent) -> Unit)?,
    ) : WearableOperationHandle {
        private val lock = Any()
        private val records = ArrayList<CanonicalObservationRecord>()
        private var started = false
        private var finished = false
        private var handle: WearableOperationHandle? = null

        fun start(reason: WearableSyncReason) {
            val listener = WearableEventListener { event ->
                when (event) {
                    is WearableEvent.Measurement -> {
                        val record = synchronized(lock) {
                            if (finished) null else canonicalRecord(event.observation, observer)
                        }
                        if (record != null) synchronized(lock) {
                            if (!finished) records += record
                        }
                    }
                    is WearableEvent.Completed -> {
                        if (event.operation == WearableOperation.HISTORICAL_SYNC) completeHistory(event)
                        else forward.onEvent(event)
                    }
                    is WearableEvent.Failed -> {
                        if (event.operation == WearableOperation.HISTORICAL_SYNC) discardPending()
                        forward.onEvent(event)
                    }
                    is WearableEvent.SessionEnded -> {
                        // A transport summary is terminal for pending generic history; never commit a partial batch.
                        discardPending()
                        forward.onEvent(event)
                    }
                    else -> forward.onEvent(event)
                }
            }
            started = true
            handle = try {
                session.syncHistory(reason, listener)
            } catch (failure: Exception) {
                forward.onEvent(WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                    de.pulselibre.wearable.core.WearableFailure(
                        de.pulselibre.wearable.core.WearableFailureKind.PROTOCOL, false,
                        failure.safeMessageOrClass(),
                    )))
                WearableOperationHandle { }
            }
        }

        private fun completeHistory(completed: WearableEvent.Completed) {
            val pending: List<CanonicalObservationRecord>
            synchronized(lock) {
                if (finished) return
                finished = true
                pending = records.toList()
                records.clear()
            }
            if (pending.isEmpty()) {
                forward.onEvent(completed)
                return
            }
            val report = try {
                historyPort.appendAtomic(pending)
            } catch (failure: Exception) {
                forward.onEvent(WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                    de.pulselibre.wearable.core.WearableFailure(
                        de.pulselibre.wearable.core.WearableFailureKind.STORAGE, false,
                        "canonical_history_import_failed_${failure.javaClass.simpleName}",
                    )))
                return
            }
            observer?.invoke(CanonicalWearableWriteEvent.History(report, pending))
            if (report.committed) {
                forward.onEvent(completed)
            } else {
                // A rolled-back / invalid / conflict history import never confirms completion.
                forward.onEvent(WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                    de.pulselibre.wearable.core.WearableFailure(
                        de.pulselibre.wearable.core.WearableFailureKind.STORAGE, false,
                        "canonical_history_import_not_committed",
                    )))
            }
        }

        private fun discardPending() {
            synchronized(lock) {
                finished = true
                records.clear()
            }
        }

        override fun cancel(reason: String?) {
            discardPending()
            handle?.cancel(reason)
        }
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

    override fun close() {
        synchronized(historyLock) {
            activeHistory?.cancel("session_closed")
            activeHistory = null
        }
        delegate.close()
    }

    override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
        synchronized(historyLock) {
            activeHistory?.cancel("session_closed")
            activeHistory = null
        }
        delegate.closeWhenQuiescent(onQuiescent)
    }

    internal val underlying: WearableSession get() = delegate
}

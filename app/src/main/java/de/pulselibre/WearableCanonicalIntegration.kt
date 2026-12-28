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
import java.util.IdentityHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
private enum class RecorderState { OPEN, CLOSE_REQUESTED, CLOSED, FAILED }

/** Observable quiescence state of one session wrapper (fixed technical states, no personal data). */
internal enum class QuiescenceCloseState { NONE, AWAITING_QUIESCENCE, TIMED_OUT, COMPLETED, FAILED }

/** Why a session wrapper was not admitted; [terminalFailure] preserves the original recorder failure. */
internal enum class CanonicalSessionRejectionReason { TERMINAL_FAILURE }

internal data class CanonicalSessionRejection(
    val reason: CanonicalSessionRejectionReason,
    val terminalFailure: Throwable?,
)

/** One-shot scheduler abstraction for bounded quiescence timeout diagnostics (testable, no per-session thread). */
internal fun interface QuiescenceScheduler {
    fun schedule(delayMs: Long, onTimeout: () -> Unit): QuiescenceScheduledTask
}

internal fun interface QuiescenceScheduledTask {
    fun cancel()
}

/** Single shared daemon scheduler; bounded one-shot tasks, canceled tasks are removed immediately. */
internal object SharedQuiescenceScheduler : QuiescenceScheduler {
    private val executor = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "wearable-canonical-quiescence").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    override fun schedule(delayMs: Long, onTimeout: () -> Unit): QuiescenceScheduledTask {
        val future = executor.schedule({
            try { onTimeout() } catch (_: Throwable) { }
        }, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return QuiescenceScheduledTask { future.cancel(false) }
    }
}

/** Fixed technical diagnostics snapshot for a recorder; no measurements, IDs or personal values. */
internal data class CanonicalRecorderDiagnostics(
    val state: String,
    val activeSessions: Int,
    val inFlightOperations: Int,
    val pendingQuiescenceCloses: Int,
    val timedOutQuiescenceCloses: Int,
    val terminalFailureType: String?,
    val generationOrdinal: Long,
)

/** Session-generation token; mutable fields are guarded by the owning recorder's state lock. */
internal class CanonicalSessionToken internal constructor(internal val id: Long) {
    internal var active = true
    internal var inFlight = 0
    internal var released = false
}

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
    private val quiescenceScheduler: QuiescenceScheduler = SharedQuiescenceScheduler,
    private val monotonicTimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val quiescenceTimeoutMs: Long = QUIESCENCE_TIMEOUT_MS,
) : Closeable {
    private val contextRef: Context = context.applicationContext
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val ownsDefaultLive = livePort == null
    private val ownsDefaultHistory = historyPort == null
    private var livePort: CanonicalObservationLiveWritePort =
        livePort ?: DatabaseCanonicalObservationStore(context)
    private var historyPort: CanonicalObservationHistoryWritePort =
        historyPort ?: DatabaseCanonicalObservationStore(context)
    /**
     * Closed owned ports of the current generation only. The map is cleared and default fields are rotated to fresh
     * store instances after every successful generation close, so it never grows with the number of sessions and
     * never retains old store generations (identity semantics were only needed within one close).
     */
    private val closedPorts = IdentityHashMap<Closeable, Boolean>()
    private var activeSessions = 0
    private var inFlightOperations = 0
    private var explicitCloseRequested = false
    private var closeAllWhenIdle = false
    private var state = RecorderState.OPEN
    private var closeFailure: Throwable? = null
    private var nextSessionId = 0L
    private var generationOrdinal = 1L
    private var pendingQuiescenceCloses = 0
    private var timedOutQuiescenceCloses = 0
    private var terminalCleanupDone = false

    internal class QuiescenceTicket internal constructor(internal val startedAtMs: Long) {
        internal var timedOut = false
        internal var completed = false
        internal var failed = false
        internal var task: QuiescenceScheduledTask? = null
    }

    init {
        require(maxHistoryRecords > 0) { "maxHistoryRecords must be positive" }
        require(quiescenceTimeoutMs > 0L) { "quiescenceTimeoutMs must be positive" }
    }

    private fun failureLocked(): Throwable =
        closeFailure ?: IllegalStateException("canonical recorder close failed")

    /**
     * Explicit recorder close. With active sessions this becomes a deferred terminal close: new sessions are
     * rejected, in-flight writes are allowed to finish, and owned default ports are closed only after the last
     * active session released (so an active session is never closed under). With no active sessions owned default
     * ports are closed once, preserving the first failure and attaching later owned-port failures as suppressed.
     * Caller-injected ports are never closed by the recorder (Owner decision Welle 16F.1 Q2): they remain usable
     * and owned by the caller after recorder/session close or failure paths.
     */
    override fun close() {
        lock.withLock {
            when (state) {
                // Terminal failure is sticky: a later close is an idempotent no-op and never resets state or reopens.
                RecorderState.FAILED -> return
                RecorderState.CLOSED -> return
                RecorderState.OPEN, RecorderState.CLOSE_REQUESTED -> {
                    explicitCloseRequested = true
                    while (inFlightOperations > 0) changed.awaitUninterruptibly()
                    when (state) {
                        RecorderState.FAILED -> return
                        RecorderState.CLOSED -> return
                        else -> {
                            if (activeSessions > 0) {
                                state = RecorderState.CLOSE_REQUESTED
                                return
                            }
                            performExplicitCloseLocked()
                        }
                    }
                }
            }
        }
    }

    /**
     * Prepares a new session token while holding [lock]. Owned default stores are recreated lazily after a clean
     * automatic/clean explicit release; failed port closes stay FAILED and block reopen, external Closeable ports are
     * never silently recreated.
     */
    private fun ensureReusableLocked(): CanonicalSessionToken {
        closeFailure?.let { throw IllegalStateException("canonical recorder close failed", it) }
        if (state == RecorderState.FAILED) {
            throw IllegalStateException("canonical recorder close failed", closeFailure)
        }
        if (explicitCloseRequested || state == RecorderState.CLOSE_REQUESTED) {
            throw IllegalStateException("canonical recorder is closing")
        }
        if (state == RecorderState.CLOSED) {
            // The clean close already rotated owned defaults to fresh instances; just re-open the recorder.
            state = RecorderState.OPEN
        }
        return CanonicalSessionToken(++nextSessionId)
    }

    /** Closes only recorder-owned default ports, each at most once; caller-injected ports are never touched. */
    private fun closeOwnedPortsLocked(): Throwable? {
        var failure: Throwable? = null
        fun closeOne(port: Any, owned: Boolean) {
            if (!owned) return
            val closeable = port as? Closeable ?: return
            if (closedPorts.containsKey(closeable)) return
            closedPorts[closeable] = true
            try {
                closeable.close()
            } catch (t: Throwable) {
                if (failure == null) failure = t else failure.addSuppressed(t)
            }
        }
        closeOne(livePort, ownsDefaultLive)
        if ((historyPort as Any) !== (livePort as Any)) closeOne(historyPort, ownsDefaultHistory)
        return failure
    }

    /**
     * Ends the current owned-port generation after all owned ports were successfully closed: releases the bounded
     * closed-port registry and prepares fresh default store instances for the next generation. Caller-injected
     * external ports are deliberately kept as the same caller-owned instances.
     */
    private fun rotateOwnedDefaultsLocked() {
        closedPorts.clear()
        if (ownsDefaultLive) livePort = DatabaseCanonicalObservationStore(context)
        if (ownsDefaultHistory) historyPort = DatabaseCanonicalObservationStore(context)
        generationOrdinal++
    }

    private fun performExplicitCloseLocked() {
        if (state == RecorderState.CLOSED) return
        if (state == RecorderState.FAILED) throw failureLocked()
        val failure = closeOwnedPortsLocked()
        explicitCloseRequested = false
        if (failure != null) {
            if (closeFailure == null) closeFailure = failure
            state = RecorderState.FAILED
            terminalCleanupDone = true
            throw failure
        }
        state = RecorderState.CLOSED
        rotateOwnedDefaultsLocked()
    }

    private fun performAutoCloseOwnedLocked() {
        if (state == RecorderState.FAILED || state == RecorderState.CLOSED) return
        val failure = closeOwnedPortsLocked()
        if (failure != null) {
            if (closeFailure == null) closeFailure = failure
            state = RecorderState.FAILED
            terminalCleanupDone = true
            throw failure
        }
        rotateOwnedDefaultsLocked()
    }

    /** Closes owned defaults exactly once after terminal failure and proven quiescence; external ports stay untouched. */
    private fun finalizeFailedCleanupLocked() {
        if (state != RecorderState.FAILED || terminalCleanupDone) return
        while (inFlightOperations > 0) changed.awaitUninterruptibly()
        terminalCleanupDone = true
        val terminal = closeFailure
        val cleanupFailure = closeOwnedPortsLocked()
        if (cleanupFailure != null && terminal != null && cleanupFailure !== terminal) {
            try { terminal.addSuppressed(cleanupFailure) } catch (_: Throwable) { }
        }
    }

    private sealed interface SessionAdmissionOutcome {
        data class Admitted(val token: CanonicalSessionToken) : SessionAdmissionOutcome
        data class Rejected(val failure: Throwable?) : SessionAdmissionOutcome
    }

    private data class SessionAdmissionAbort(
        val terminalFailure: Throwable?,
        val closing: Boolean,
        val cleanupFailure: Throwable?,
    )

    /**
     * Admits a session token before any adapter selection/session creation. Terminal FAILED is rejected explicitly
     * with the preserved terminal failure; closing/failed-close-check states keep throwing from ensureReusableLocked.
     */
    private fun admitSessionLocked(): SessionAdmissionOutcome {
        if (state == RecorderState.FAILED) {
            return SessionAdmissionOutcome.Rejected(closeFailure)
        }
        val token = ensureReusableLocked()
        activeSessions++
        return SessionAdmissionOutcome.Admitted(token)
    }

    /**
     * Cancels an admitted but never published session-open attempt without leaking activeSessions or resources.
     * Failure while closing a late adapter session is terminal: its outcome is uncertain, so this recorder cannot
     * rotate/reopen owned ports. If another terminal failure already exists, preserve it and suppress this cleanup
     * failure.
     */
    private fun abortSessionAdmission(
        token: CanonicalSessionToken,
        admissionCleanupFailure: Throwable? = null,
    ): SessionAdmissionAbort = lock.withLock {
        val wasClosing = explicitCloseRequested || state == RecorderState.CLOSE_REQUESTED || closeAllWhenIdle
        if (!token.released) {
            token.active = false
            token.released = true
            if (activeSessions > 0) activeSessions--
        }
        if (admissionCleanupFailure != null) {
            val existingFailure = closeFailure
            if (existingFailure == null) {
                closeFailure = admissionCleanupFailure
                state = RecorderState.FAILED
            } else if (existingFailure !== admissionCleanupFailure) {
                try { existingFailure.addSuppressed(admissionCleanupFailure) } catch (_: Throwable) { }
            }
            explicitCloseRequested = false
            closeAllWhenIdle = false
        }
        var cleanupFailure: Throwable? = null
        if (activeSessions == 0) {
            when {
                state == RecorderState.FAILED -> finalizeFailedCleanupLocked()
                state == RecorderState.CLOSED -> Unit
                explicitCloseRequested || closeAllWhenIdle -> {
                    closeAllWhenIdle = false
                    try {
                        performExplicitCloseLocked()
                    } catch (t: Throwable) {
                        cleanupFailure = t
                    }
                }
                state != RecorderState.CLOSE_REQUESTED -> {
                    try {
                        performAutoCloseOwnedLocked()
                    } catch (t: Throwable) {
                        cleanupFailure = t
                    }
                }
            }
        }
        changed.signalAll()
        SessionAdmissionAbort(
            terminalFailure = closeFailure,
            closing = wasClosing && closeFailure == null,
            cleanupFailure = cleanupFailure,
        )
    }

    /** True only while the session token is still admitted to an OPEN recorder generation. */
    internal fun isSessionUsable(token: CanonicalSessionToken): Boolean = lock.withLock {
        token.active && !token.released && state == RecorderState.OPEN &&
            !explicitCloseRequested && closeFailure == null
    }

    private fun deactivateLocked(token: CanonicalSessionToken) {
        token.active = false
    }

    /** Blocks new callbacks for this session immediately; in-flight admitted operations may still complete. */
    internal fun deactivateSession(token: CanonicalSessionToken) {
        lock.withLock { deactivateLocked(token) }
    }

    internal fun isSessionActive(token: CanonicalSessionToken): Boolean = lock.withLock {
        token.active && !token.released
    }

    private fun awaitTokenIdleLocked(token: CanonicalSessionToken) {
        deactivateLocked(token)
        while (token.inFlight > 0) changed.awaitUninterruptibly()
    }

    private fun beginHistoryCommit(token: CanonicalSessionToken): CanonicalObservationHistoryWritePort? = lock.withLock {
        if (!token.active || token.released || state == RecorderState.FAILED || state == RecorderState.CLOSED) {
            null
        } else {
            token.inFlight++
            inFlightOperations++
            historyPort
        }
    }

    private fun endOperation(token: CanonicalSessionToken) {
        lock.withLock {
            if (token.inFlight > 0) token.inFlight--
            if (inFlightOperations > 0) inFlightOperations--
            changed.signalAll()
        }
    }

    /** Normal session release: deactivates, waits for admitted writes, closes owned defaults only (never external). */
    internal fun releaseSession(token: CanonicalSessionToken) {
        lock.withLock {
            awaitTokenIdleLocked(token)
            if (token.released) return
            token.released = true
            if (activeSessions > 0) activeSessions--
            if (activeSessions == 0) {
                when {
                    state == RecorderState.FAILED -> finalizeFailedCleanupLocked()
                    state == RecorderState.CLOSED -> Unit
                    explicitCloseRequested || closeAllWhenIdle -> {
                        closeAllWhenIdle = false
                        performExplicitCloseLocked()
                    }
                    else -> performAutoCloseOwnedLocked()
                }
            }
        }
    }

    /**
     * Delegate close failure transitions this recorder permanently to FAILED (sticky terminal error). [primary] is
     * preserved as the primary exception returned to the failing caller; cleanup of recorder-owned default ports is
     * deferred until all remaining active sessions have released (proven quiescence) and any owned-port failure is
     * attached as suppressed. Caller-owned external ports are never closed. A later close() never resets FAILED or
     * reopens default stores; already admitted writes finish under the existing in-flight guard.
     */
    internal fun releaseSessionAfterDelegateFailure(token: CanonicalSessionToken, primary: Throwable): Throwable {
        lock.withLock {
            awaitTokenIdleLocked(token)
            if (token.released) return primary
            token.released = true
            if (activeSessions > 0) activeSessions--
            if (state != RecorderState.FAILED) {
                state = RecorderState.FAILED
                closeFailure = primary
            } else {
                val existing = closeFailure
                if (existing == null) {
                    closeFailure = primary
                } else if (existing !== primary) {
                    try { existing.addSuppressed(primary) } catch (_: Throwable) { }
                }
            }
            explicitCloseRequested = false
            closeAllWhenIdle = false
            if (activeSessions == 0) finalizeFailedCleanupLocked()
            changed.signalAll()
            return primary
        }
    }

    internal fun technicalDiagnostics(): CanonicalRecorderDiagnostics = lock.withLock {
        CanonicalRecorderDiagnostics(
            state = state.name,
            activeSessions = activeSessions,
            inFlightOperations = inFlightOperations,
            pendingQuiescenceCloses = pendingQuiescenceCloses,
            timedOutQuiescenceCloses = timedOutQuiescenceCloses,
            terminalFailureType = closeFailure?.javaClass?.simpleName,
            generationOrdinal = generationOrdinal,
        )
    }

    internal fun terminalFailureOrNull(): Throwable? = lock.withLock { closeFailure }

    /** Waits for already admitted operations of this session to finish without releasing the token/generation. */
    internal fun awaitSessionIdle(token: CanonicalSessionToken) {
        lock.withLock {
            while (!token.released && token.inFlight > 0) changed.awaitUninterruptibly()
        }
    }

    internal fun beginQuiescenceWait(token: CanonicalSessionToken): QuiescenceTicket? = lock.withLock {
        if (token.released) return@withLock null
        pendingQuiescenceCloses++
        QuiescenceTicket(monotonicTimeMs())
    }

    internal fun scheduleQuiescenceTimeout(ticket: QuiescenceTicket, onTimedOut: () -> Unit) {
        // Scheduled one millisecond after the documented timeout so the monotonic elapsed check is unambiguous.
        val task = quiescenceScheduler.schedule(quiescenceTimeoutMs + 1L) {
            var marked = false
            lock.withLock {
                ticket.task = null
                if (!ticket.completed && !ticket.failed && !ticket.timedOut) {
                    if (monotonicTimeMs() - ticket.startedAtMs >= quiescenceTimeoutMs) {
                        ticket.timedOut = true
                        timedOutQuiescenceCloses++
                        marked = true
                    }
                }
            }
            if (marked) {
                try { onTimedOut() } catch (_: Throwable) { }
                WearableCanonicalDiagnostics.recordQuiescenceTimeout(contextRef)
            }
        }
        lock.withLock {
            if (ticket.completed || ticket.failed || ticket.timedOut) task.cancel()
            else ticket.task = task
        }
    }

    /** Returns whether the quiescence callback arrived after the timeout diagnostic was recorded. */
    internal fun completeQuiescenceWait(ticket: QuiescenceTicket): Boolean = lock.withLock {
        if (ticket.completed || ticket.failed) return@withLock false
        ticket.completed = true
        if (pendingQuiescenceCloses > 0) pendingQuiescenceCloses--
        val wasTimedOut = ticket.timedOut
        if (wasTimedOut && timedOutQuiescenceCloses > 0) timedOutQuiescenceCloses--
        ticket.task?.cancel()
        ticket.task = null
        wasTimedOut
    }

    internal fun failQuiescenceWait(ticket: QuiescenceTicket) {
        lock.withLock {
            if (!ticket.completed && !ticket.failed) {
                ticket.failed = true
                if (pendingQuiescenceCloses > 0) pendingQuiescenceCloses--
                if (ticket.timedOut && timedOutQuiescenceCloses > 0) timedOutQuiescenceCloses--
            }
            ticket.task?.cancel()
            ticket.task = null
        }
    }

    internal fun recordQuiescenceLateCallback() = WearableCanonicalDiagnostics.recordQuiescenceLateCallback(contextRef)
    internal fun recordQuiescenceDuplicateCallback() =
        WearableCanonicalDiagnostics.recordQuiescenceDuplicateCallback(contextRef)

    fun openSession(
        registry: WearableAdapterRegistry,
        identity: WearableIdentity,
        observer: ((CanonicalWearableWriteEvent) -> Unit)? = null,
    ): CanonicalWearableSession? {
        // State check + token admission happen before adapter selection/session creation; no adapter call occurs
        // under the recorder lock, and terminal FAILED returns an explicitly rejected wrapper without opening any
        // adapter/session/transport/collection/history resource.
        val admission = lock.withLock { admitSessionLocked() }
        if (admission is SessionAdmissionOutcome.Rejected) {
            return CanonicalWearableSession.rejected(this, identity, admission.failure, observer)
        }
        val token = (admission as SessionAdmissionOutcome.Admitted).token
        val adapter = try {
            registry.adapterFor(identity)
        } catch (t: Throwable) {
            val abort = abortSessionAdmission(token)
            if (abort.cleanupFailure != null && abort.cleanupFailure !== t) t.addSuppressed(abort.cleanupFailure)
            throw t
        }
        if (adapter == null) {
            val abort = abortSessionAdmission(token)
            if (abort.terminalFailure != null) {
                return CanonicalWearableSession.rejected(this, identity, abort.terminalFailure, observer)
            }
            if (abort.cleanupFailure != null) throw abort.cleanupFailure
            if (abort.closing) throw IllegalStateException("canonical recorder is closing")
            return null
        }
        var opened: WearableSession? = null
        var openFailure: Throwable? = null
        try {
            opened = adapter.openSession(identity)
        } catch (t: Throwable) {
            openFailure = t
        }
        if (openFailure != null) {
            val abort = abortSessionAdmission(token)
            if (abort.cleanupFailure != null && abort.cleanupFailure !== openFailure) {
                openFailure.addSuppressed(abort.cleanupFailure)
            }
            if (abort.terminalFailure != null) {
                return CanonicalWearableSession.rejected(this, identity, abort.terminalFailure, observer)
            }
            if (abort.closing) throw IllegalStateException("canonical recorder is closing", openFailure)
            if (abort.cleanupFailure != null) throw abort.cleanupFailure
            if (openFailure is Exception) return null
            throw openFailure
        }
        val session = opened!!
        if (!isSessionUsable(token)) {
            // The recorder became terminal/closing while the adapter session was being created: close the just
            // opened resource before releasing the admission, and never publish a usable session.
            var closeFailure: Throwable? = null
            try {
                session.close()
            } catch (t: Throwable) {
                closeFailure = t
            }
            val abort = abortSessionAdmission(token, closeFailure)
            val terminal = abort.terminalFailure
            if (terminal != null) {
                if (terminal === closeFailure) {
                    throw IllegalStateException("canonical recorder close failed", terminal)
                }
                if (closeFailure != null && closeFailure !== terminal) {
                    try { terminal.addSuppressed(closeFailure) } catch (_: Throwable) { }
                }
                return CanonicalWearableSession.rejected(this, identity, terminal, observer)
            }
            if (abort.closing) throw IllegalStateException("canonical recorder is closing", closeFailure)
            if (abort.cleanupFailure != null) {
                if (closeFailure != null && closeFailure !== abort.cleanupFailure) {
                    try { abort.cleanupFailure.addSuppressed(closeFailure) } catch (_: Throwable) { }
                }
                throw abort.cleanupFailure
            }
            if (closeFailure != null) throw closeFailure
            throw IllegalStateException("canonical session admission invalidated")
        }
        return CanonicalWearableSession(session, this, token, observer)
    }

    /**
     * Admission and write are coordinated by [lock]: a callback either registers as in-flight while its session token
     * is active, or is rejected as SESSION_CLOSED. Deactivation cannot race between the check and the write because
     * both happen under the same lock; close waits for registered in-flight operations rather than closing under them.
     *
     * Linearization/callback order (Welle 16F.1): admission under [lock] -> storage/diagnostic write outside [lock] ->
     * [endOperation] under [lock] -> external observer and forward callbacks outside [lock] and outside in-flight
     * accounting. Reentrant recorder/session close from an observer therefore cannot wait for its own operation;
     * concurrent close still waits for every admitted write before closing owned stores. Results/failures are carried
     * unchanged from the write into the observer event.
     */
    fun liveListener(
        token: CanonicalSessionToken,
        forward: WearableEventListener,
        observer: ((CanonicalWearableWriteEvent) -> Unit)? = null,
    ): WearableEventListener = WearableEventListener { event ->
        if (event is WearableEvent.Measurement) {
            val port = lock.withLock {
                if (!token.active || token.released || state == RecorderState.FAILED ||
                    state == RecorderState.CLOSED) {
                    null
                } else {
                    token.inFlight++
                    inFlightOperations++
                    livePort
                }
            }
            val notification = if (port == null) {
                CanonicalWearableWriteEvent.Skipped(event.observation.metricId, "SESSION_CLOSED")
            } else {
                try {
                    persistLive(port, event.observation)
                } catch (failure: Exception) {
                    WearableCanonicalDiagnostics.recordLiveException(contextRef, failure.javaClass.simpleName)
                    CanonicalWearableWriteEvent.Skipped(event.observation.metricId,
                        "integration_exception_${failure.javaClass.simpleName}")
                } finally {
                    endOperation(token)
                }
            }
            // External callbacks run only after the in-flight operation is complete and no recorder lock is held.
            notifyObserver(observer, notification)
        }
        notifyForward(forward, event)
    }

    fun syncHistory(
        session: WearableSession,
        token: CanonicalSessionToken,
        reason: WearableSyncReason,
        forward: WearableEventListener,
        observer: ((CanonicalWearableWriteEvent) -> Unit)? = null,
    ): WearableOperationHandle = HistorySession(session, token, forward, observer).also { it.start(reason) }

    /** Storage/diagnostic-only part of a live write; never invokes external callbacks or waits for another write. */
    private fun persistLive(
        port: CanonicalObservationLiveWritePort,
        observation: de.pulselibre.wearable.core.WearableObservation,
    ): CanonicalWearableWriteEvent = when (val decision = canonicalDecision(observation)) {
        is CanonicalDecision.Skipped -> {
            // Expected legacy CIRQA markers are not storage/invalid errors; real rejected generic
            // observations are diagnosed without requiring an optional observer.
            if (!decision.expectedCirqaMarker) {
                WearableCanonicalDiagnostics.recordLiveSkipped(contextRef, decision.reason)
            }
            CanonicalWearableWriteEvent.Skipped(decision.metricId, decision.reason)
        }
        is CanonicalDecision.Admitted -> {
            val record = decision.record
            val outcome = port.appendOne(record)
            WearableCanonicalDiagnostics.recordLiveOutcome(contextRef, outcome)
            CanonicalWearableWriteEvent.Live(record, outcome)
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
        private val token: CanonicalSessionToken,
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
            if (!isSessionUsable(token)) {
                val send = synchronized(lock) {
                    if (state == HistoryState.COLLECTING) {
                        state = HistoryState.TERMINATED
                        claimTerminalForwardLocked()
                    } else false
                }
                if (send) {
                    val terminal = terminalFailureOrNull()
                    val code = if (terminal != null) {
                        "canonical_history_terminal_failure_${terminal.javaClass.simpleName}"
                    } else {
                        "canonical_history_session_inactive"
                    }
                    WearableCanonicalDiagnostics.recordHistoryFailure(
                        contextRef,
                        if (terminal != null) "history_storage_failure" else "history_cancelled",
                        null,
                    )
                    notifyForward(forward, WearableEvent.Failed(
                        WearableOperation.HISTORICAL_SYNC,
                        WearableFailure(
                            if (terminal != null) WearableFailureKind.STORAGE else WearableFailureKind.CANCELLED,
                            false,
                            code,
                        ),
                    ))
                }
                return
            }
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
            if (!isSessionActive(token)) return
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
            val port = beginHistoryCommit(token)
            if (port == null) {
                val send = synchronized(lock) {
                    state = HistoryState.TERMINATED
                    claimTerminalForwardLocked()
                }
                WearableCanonicalDiagnostics.recordHistoryFailure(contextRef, "history_cancelled", null)
                WearableCanonicalDiagnostics.recordHistoryPendingDiscarded(contextRef, pending.size)
                if (send) notifyForward(forward, WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                    WearableFailure(WearableFailureKind.CANCELLED, false, "canonical_history_import_cancelled")))
                return
            }
            var report: CanonicalObservationWriteReport? = null
            var appendFailure: Exception? = null
            try {
                report = port.appendAtomic(pending, cancelled = { synchronized(lock) { cancelRequested } })
            } catch (failure: Exception) {
                appendFailure = failure
            } finally {
                endOperation(token)
            }
            val committedReport = report
            if (committedReport == null) {
                val failure = appendFailure ?: IllegalStateException("canonical history append failed")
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
            if (!committedReport.hasConsistentResultPartition) {
                val send = synchronized(lock) {
                    state = HistoryState.TERMINATED
                    claimTerminalForwardLocked()
                }
                // Fail closed: never notify the History observer or forward Completed for an inconsistent port report.
                WearableCanonicalDiagnostics.recordHistoryReport(contextRef, committedReport)
                WearableCanonicalDiagnostics.recordHistoryPendingDiscarded(contextRef, pending.size)
                if (send) notifyForward(forward, WearableEvent.Failed(WearableOperation.HISTORICAL_SYNC,
                    WearableFailure(WearableFailureKind.STORAGE, false, "canonical_history_result_invalid")))
                return
            }
            val cancelledAtResult = synchronized(lock) {
                state = HistoryState.TERMINATED
                cancelRequested
            }
            WearableCanonicalDiagnostics.recordHistoryReport(contextRef, committedReport)
            notifyObserver(observer, CanonicalWearableWriteEvent.History(committedReport, pending))
            val send = synchronized(lock) { claimTerminalForwardLocked() }
            if (committedReport.committed) {
                if (send) notifyForward(forward, completed)
            } else if (send) {
                val cancelled = committedReport.cancelled ||
                    (cancelledAtResult && committedReport.persistenceUncertainCount == 0 &&
                        committedReport.storageFailureCount == 0 && committedReport.conflictCount == 0 &&
                        committedReport.invalidCount == 0)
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
        /** Bounded diagnostic timeout for a missing delegate quiescence callback; never releases resources itself. */
        const val QUIESCENCE_TIMEOUT_MS = 5_000L
    }
}

private fun Exception.safeMessageOrClass(): String = message?.take(120) ?: javaClass.simpleName

/** Session wrapper keeping the single adapter session lifecycle while attaching canonical live/history ingress. */
internal class CanonicalWearableSession private constructor(
    private val delegate: WearableSession?,
    private val recorder: WearableCanonicalRecorder,
    private val token: CanonicalSessionToken?,
    private val observer: ((CanonicalWearableWriteEvent) -> Unit)?,
    private val requestedIdentity: WearableIdentity,
    private val requestedProfile: WearableProfile,
    internal val rejection: CanonicalSessionRejection?,
) : WearableSession {
    internal constructor(
        delegate: WearableSession,
        recorder: WearableCanonicalRecorder,
        token: CanonicalSessionToken,
        observer: ((CanonicalWearableWriteEvent) -> Unit)? = null,
    ) : this(delegate, recorder, token, observer, delegate.identity, delegate.profile, null)

    override val identity: WearableIdentity get() = requestedIdentity
    override val profile: WearableProfile get() = requestedProfile

    internal val isRejected: Boolean get() = rejection != null

    /** Preserves the original recorder terminal failure for both admitted (after close failure) and rejected sessions. */
    internal fun terminalFailureOrNull(): Throwable? =
        rejection?.terminalFailure ?: recorder.terminalFailureOrNull()

    private val historyLock = Any()
    private var activeHistory: WearableOperationHandle? = null

    private var localBandActivity: ((Int) -> Unit)? = null
    /** Preserves the existing CIRQA activity bridge for production callers through the wrapper. */
    var onBandActivity: ((Int) -> Unit)?
        get() = if (rejection != null) localBandActivity else (delegate as? CirqaWearableSession)?.onBandActivity
        set(value) {
            if (rejection != null) {
                localBandActivity = value
            } else {
                (delegate as? CirqaWearableSession)?.onBandActivity = value
            }
        }

    private fun rejectionFailure(): WearableFailure {
        val failure = rejection?.terminalFailure
        val type = failure?.javaClass?.simpleName ?: "TerminalFailure"
        return WearableFailure(WearableFailureKind.STORAGE, false, "canonical_recorder_terminal_failure_$type")
    }

    private fun inactiveFailure(): WearableFailure =
        WearableFailure(WearableFailureKind.STORAGE, false, "canonical_session_inactive")

    private fun emitFailure(listener: WearableEventListener, operation: WearableOperation, failure: WearableFailure) {
        try { listener.onEvent(WearableEvent.Failed(operation, failure)) } catch (_: Exception) { }
    }

    private fun operationFor(mode: WearableCollectionMode): WearableOperation = when (mode) {
        WearableCollectionMode.FULL_RECORDING -> WearableOperation.FULL_RECORDING
        WearableCollectionMode.VISIBLE_REALTIME -> WearableOperation.VISIBLE_REALTIME
        WearableCollectionMode.ACTIVITY_WATCH -> WearableOperation.ACTIVITY_WATCH
        WearableCollectionMode.STOPPED -> WearableOperation.FULL_RECORDING
    }

    override fun bindTransportReservation(reservation: de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation) {
        if (rejection != null) return
        val currentToken = token ?: return
        if (!recorder.isSessionUsable(currentToken)) return
        delegate!!.bindTransportReservation(reservation)
    }

    override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
        if (rejection != null) {
            emitFailure(listener, operationFor(mode), rejectionFailure())
            return
        }
        val currentToken = token
        if (currentToken == null || !recorder.isSessionUsable(currentToken)) {
            emitFailure(listener, operationFor(mode), inactiveFailure())
            return
        }
        val required = when (mode) {
            WearableCollectionMode.FULL_RECORDING, WearableCollectionMode.VISIBLE_REALTIME -> WearableCapability.LIVE_METRICS
            WearableCollectionMode.ACTIVITY_WATCH -> WearableCapability.ACTIVITY_DETECTION
            WearableCollectionMode.STOPPED -> null
        }
        if (required != null && required !in profile.capabilities) {
            emitFailure(listener, operationFor(mode), WearableFailure(
                WearableFailureKind.UNAVAILABLE, false, "Required wearable capability missing: ${required.name}",
            ))
            return
        }
        delegate!!.startCollection(mode, recorder.liveListener(currentToken, listener, observer))
    }

    override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
        if (rejection != null) {
            emitFailure(listener, WearableOperation.HISTORICAL_SYNC, rejectionFailure())
            return WearableOperationHandle { }
        }
        val currentToken = token
        if (currentToken == null || !recorder.isSessionUsable(currentToken)) {
            emitFailure(listener, WearableOperation.HISTORICAL_SYNC, inactiveFailure())
            return WearableOperationHandle { }
        }
        if (WearableCapability.HISTORICAL_SYNC !in profile.capabilities) {
            emitFailure(listener, WearableOperation.HISTORICAL_SYNC, WearableFailure(
                WearableFailureKind.UNAVAILABLE, false, "Required wearable capability missing: HISTORICAL_SYNC",
            ))
            return WearableOperationHandle { }
        }
        val handle = recorder.syncHistory(delegate!!, currentToken, reason, listener, observer)
        synchronized(historyLock) { activeHistory = handle }
        return object : WearableOperationHandle {
            override fun cancel(reason: String?) {
                synchronized(historyLock) { if (activeHistory === handle) activeHistory = null }
                handle.cancel(reason)
            }
        }
    }

    override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle {
        if (rejection != null) {
            emitFailure(listener, WearableOperation.METADATA_REFRESH, rejectionFailure())
            return WearableOperationHandle { }
        }
        val currentToken = token
        if (currentToken == null || !recorder.isSessionUsable(currentToken)) {
            emitFailure(listener, WearableOperation.METADATA_REFRESH, inactiveFailure())
            return WearableOperationHandle { }
        }
        if (WearableCapability.DEVICE_METADATA !in profile.capabilities) {
            emitFailure(listener, WearableOperation.METADATA_REFRESH, WearableFailure(
                WearableFailureKind.UNAVAILABLE, false, "Required wearable capability missing: DEVICE_METADATA",
            ))
            return WearableOperationHandle { }
        }
        return delegate!!.refreshMetadata(listener)
    }

    override fun requestEndActivity(): Boolean {
        if (rejection != null) return false
        val currentToken = token ?: return false
        if (!recorder.isSessionUsable(currentToken)) return false
        return if (WearableCapability.ACTIVITY_CONTROL in profile.capabilities) delegate!!.requestEndActivity() else false
    }

    private fun takeActiveHistory(): WearableOperationHandle? = synchronized(historyLock) {
        val current = activeHistory
        activeHistory = null
        current
    }

    private val closeStarted = AtomicBoolean(false)
    @Volatile internal var quiescenceState: QuiescenceCloseState =
        if (rejection != null) QuiescenceCloseState.FAILED else QuiescenceCloseState.NONE
    private val quiescenceLock = Any()
    private var quiescenceTicket: WearableCanonicalRecorder.QuiescenceTicket? = null
    private var quiescenceCallbackSeen = false
    private var quiescenceCallbackReady = false
    private var quiescenceDelegateActive = false
    private var quiescenceDelegateSucceeded = false
    private var quiescenceDelegateFailed: Throwable? = null
    private var quiescenceCompletionClaimed = false
    private var quiescenceUserDelivered = false
    private var quiescenceUserCallbackFailure: Throwable? = null

    private fun deliverUserQuiescenceCallback(onQuiescent: () -> Unit): Throwable? {
        val deliver = synchronized(quiescenceLock) {
            if (quiescenceUserDelivered) {
                false
            } else {
                quiescenceUserDelivered = true
                true
            }
        }
        if (!deliver) return null
        return try {
            onQuiescent()
            null
        } catch (t: Throwable) {
            t
        }
    }

    private fun finishQuiescenceRelease(userFailure: Throwable? = null, throwUserFailureOnSuccess: Boolean = false) {
        val currentToken = token!!
        val releaseFailure = try {
            recorder.releaseSession(currentToken)
            null
        } catch (t: Throwable) {
            t
        }
        synchronized(quiescenceLock) {
            quiescenceTicket = null
            quiescenceState = if (releaseFailure == null) {
                QuiescenceCloseState.COMPLETED
            } else {
                QuiescenceCloseState.FAILED
            }
        }
        if (releaseFailure != null) {
            if (userFailure != null && userFailure !== releaseFailure) {
                try { releaseFailure.addSuppressed(userFailure) } catch (_: Throwable) { }
            }
            throw releaseFailure
        }
        if (throwUserFailureOnSuccess && userFailure != null) throw userFailure
    }

    private fun onDelegateQuiescenceCallback(onQuiescent: () -> Unit) {
        var finishOnCallbackThread = false
        var recordLate = false
        var recordDuplicate = false
        synchronized(quiescenceLock) {
            when {
                rejection != null || quiescenceDelegateFailed != null -> recordDuplicate = true
                quiescenceCallbackSeen -> recordDuplicate = true
                else -> {
                    quiescenceCallbackSeen = true
                    val ticket = quiescenceTicket
                    quiescenceTicket = null
                    val wasTimedOut = ticket?.let { recorder.completeQuiescenceWait(it) } ?: false
                    if (wasTimedOut) recordLate = true
                }
            }
        }
        if (recordDuplicate) recorder.recordQuiescenceDuplicateCallback()
        if (recordLate) recorder.recordQuiescenceLateCallback()
        if (recordDuplicate) return

        // The delegate invoked its quiescence callback: drain already-admitted writes, notify the user callback
        // exactly once, but do not release/rotate the generation until the delegate close call has finished.
        recorder.awaitSessionIdle(token!!)
        val userFailure = deliverUserQuiescenceCallback(onQuiescent)
        if (userFailure != null) {
            synchronized(quiescenceLock) { quiescenceUserCallbackFailure = userFailure }
        }
        synchronized(quiescenceLock) {
            quiescenceCallbackReady = true
            if (!quiescenceDelegateActive && quiescenceDelegateSucceeded &&
                quiescenceDelegateFailed == null && !quiescenceCompletionClaimed) {
                quiescenceCompletionClaimed = true
                finishOnCallbackThread = true
            }
        }
        if (finishOnCallbackThread) {
            finishQuiescenceRelease(userFailure, throwUserFailureOnSuccess = true)
            return
        }
        if (userFailure != null) throw userFailure
    }

    private fun handleDelegateQuiescenceFailure(onQuiescent: () -> Unit, failure: Throwable): Throwable {
        var callbackSeen: Boolean
        var pendingTicket: WearableCanonicalRecorder.QuiescenceTicket?
        var knownUserFailure: Throwable?
        var propagatedUserError: Boolean
        synchronized(quiescenceLock) {
            quiescenceDelegateActive = false
            knownUserFailure = quiescenceUserCallbackFailure
            propagatedUserError = knownUserFailure != null && failure === knownUserFailure
            if (propagatedUserError) {
                // The delegate close call aborted only because it propagated the external user callback exception.
                // This is not a storage/delegate failure; release as a normal completed session and rethrow user error.
                quiescenceDelegateSucceeded = true
                quiescenceCompletionClaimed = true
                callbackSeen = true
                pendingTicket = null
            } else {
                quiescenceDelegateFailed = failure
                quiescenceCompletionClaimed = true
                callbackSeen = quiescenceCallbackSeen
                pendingTicket = quiescenceTicket
                quiescenceTicket = null
                quiescenceState = QuiescenceCloseState.FAILED
            }
        }
        if (propagatedUserError) {
            finishQuiescenceRelease(knownUserFailure, throwUserFailureOnSuccess = true)
            return failure // unreachable unless release throws, finish throws releaseFailure or userError
        }
        if (!callbackSeen && pendingTicket != null) {
            recorder.failQuiescenceWait(pendingTicket)
        }
        val primary = recorder.releaseSessionAfterDelegateFailure(token!!, failure)
        if (knownUserFailure != null && knownUserFailure !== primary) {
            try { primary.addSuppressed(knownUserFailure) } catch (_: Throwable) { }
        }
        return primary
    }

    override fun close() {
        if (!closeStarted.compareAndSet(false, true)) return
        if (rejection != null) return
        val currentToken = token!!
        // Cancel active history and block new callbacks immediately; release waits for admitted writes.
        takeActiveHistory()?.cancel("session_closed")
        recorder.deactivateSession(currentToken)
        val delegateFailure = try {
            delegate!!.close()
            null
        } catch (t: Throwable) {
            t
        }
        if (delegateFailure != null) {
            throw recorder.releaseSessionAfterDelegateFailure(currentToken, delegateFailure)
        }
        recorder.releaseSession(currentToken)
    }

    override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
        if (!closeStarted.compareAndSet(false, true)) return
        if (rejection != null) {
            quiescenceState = QuiescenceCloseState.FAILED
            return
        }
        val currentToken = token!!
        val currentDelegate = delegate!!
        takeActiveHistory()?.cancel("session_closed")
        recorder.deactivateSession(currentToken)
        val ticket = recorder.beginQuiescenceWait(currentToken)
        synchronized(quiescenceLock) {
            quiescenceTicket = ticket
            quiescenceDelegateActive = true
            if (ticket != null) {
                quiescenceState = QuiescenceCloseState.AWAITING_QUIESCENCE
            }
        }
        if (ticket != null) {
            recorder.scheduleQuiescenceTimeout(ticket) {
                synchronized(quiescenceLock) {
                    if (quiescenceState == QuiescenceCloseState.AWAITING_QUIESCENCE &&
                        !quiescenceCallbackSeen && quiescenceDelegateFailed == null) {
                        quiescenceState = QuiescenceCloseState.TIMED_OUT
                    }
                }
            }
        }
        var delegateFailure: Throwable? = null
        try {
            currentDelegate.closeWhenQuiescent {
                onDelegateQuiescenceCallback(onQuiescent)
            }
        } catch (t: Throwable) {
            delegateFailure = t
        }
        if (delegateFailure != null) {
            val primary = handleDelegateQuiescenceFailure(onQuiescent, delegateFailure)
            throw primary
        }
        var claimFinish = false
        synchronized(quiescenceLock) {
            quiescenceDelegateActive = false
            quiescenceDelegateSucceeded = true
            if (quiescenceCallbackSeen && quiescenceCallbackReady && !quiescenceCompletionClaimed) {
                quiescenceCompletionClaimed = true
                claimFinish = true
            }
        }
        if (claimFinish) {
            // The external onQuiescent callback already ran exactly once during/after callback admission.
            finishQuiescenceRelease()
        }
    }

    internal val underlying: WearableSession get() = delegate
        ?: throw IllegalStateException("rejected session has no underlying adapter session")

    internal companion object {
        fun rejected(
            recorder: WearableCanonicalRecorder,
            identity: WearableIdentity,
            terminalFailure: Throwable?,
            observer: ((CanonicalWearableWriteEvent) -> Unit)?,
        ): CanonicalWearableSession = CanonicalWearableSession(
            delegate = null,
            recorder = recorder,
            token = null,
            observer = observer,
            requestedIdentity = identity,
            requestedProfile = WearableProfile("canonical-recorder-rejected", emptySet(), emptySet()),
            rejection = CanonicalSessionRejection(CanonicalSessionRejectionReason.TERMINAL_FAILURE, terminalFailure),
        )
    }
}

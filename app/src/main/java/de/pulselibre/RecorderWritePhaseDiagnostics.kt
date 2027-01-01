package de.pulselibre

import java.util.concurrent.TimeUnit

/** Fixed, payload-free phases in the live recorder's synchronous SQLite append path. */
internal enum class RecorderWritePhase {
    IDLE,
    APPEND_MONITOR_WAIT,
    EVENT_BUILD,
    STORE_LOCK_WAIT,
    STORE_HANDLE_OPEN,
    WRITE_GATE_WAIT,
    DATABASE_HELPER_MONITOR_WAIT,
    DATABASE_CONNECTION,
    SQLITE_AUTOCOMMIT_INSERT,
    SQLITE_BUSY_RETRY,
    SQLITE_BUSY_BACKOFF,
    COMPLETION_CALLBACK,
    DRAIN_WAIT,
    DRAINED,
}

internal enum class CoordinatedWriteKind {
    RECORDER_EVENT,
    FIT_IMPORT,
    OBSERVATION_WRITE,
    UNIFIED_REFRESH,
    ROLLUP,
    MAINTENANCE,
    BACKUP,
    OTHER,
}

internal data class RecorderPhaseDuration(val count: Long, val totalMs: Long, val maxMs: Long)

internal data class RecorderWritePhaseSnapshot(
    val current: RecorderWritePhase,
    val activeMs: Long?,
    val durations: Map<RecorderWritePhase, RecorderPhaseDuration>,
    val gateOwner: CoordinatedWriteKind?,
)

/**
 * One bounded phase recorder per recorder service. The recorder path updates fixed-size enum-indexed arrays under
 * one tiny monitor without allocating per phase transition; sampling copies only the bounded arrays under that
 * monitor and formats outside it. The monitor is never held across store, gate, SQLite or callback work.
 */
internal class RecorderWritePhaseTracker(
    private val nanoTime: java.util.function.LongSupplier = java.util.function.LongSupplier { System.nanoTime() },
    private val gateOwner: () -> CoordinatedWriteKind? = CirqaSqliteWriteGate::activeOwner,
) {
    private val lock = Any()
    private val counts = LongArray(RecorderWritePhase.entries.size)
    private val totalsNs = LongArray(RecorderWritePhase.entries.size)
    private val maximaNs = LongArray(RecorderWritePhase.entries.size)
    private var current = RecorderWritePhase.IDLE
    private var startedAtNs: Long = 0L
    /**
     * Stop/drain phases are driven by the main thread while the ordered writer may still finish an append.
     * Keep them separate from [current] so a concurrent stop can never shorten or overwrite a writer phase.
     */
    private var stopPhase: RecorderWritePhase? = null
    private var stopStartedAtNs: Long = 0L
    /** Incremented under [lock] on every state change so stale gate-owner samples can be rejected. */
    @Volatile private var version = 0L

    fun enter(next: RecorderWritePhase) {
        when (next) {
            RecorderWritePhase.IDLE -> finishPhase()
            RecorderWritePhase.DRAIN_WAIT -> enterDrainWait()
            RecorderWritePhase.DRAINED -> enterDrained()
            else -> {
                synchronized(lock) {
                    val now = nanoTime.getAsLong()
                    accrueLocked(now)
                    current = next
                    startedAtNs = now
                    version++
                }
            }
        }
    }

    /** Stop was requested; the writer keeps its own active phase until its task finishes. */
    fun enterDrainWait() {
        synchronized(lock) {
            if (stopPhase == RecorderWritePhase.DRAIN_WAIT) return
            stopPhase = RecorderWritePhase.DRAIN_WAIT
            stopStartedAtNs = nanoTime.getAsLong()
            version++
        }
    }

    /** Writer drained: finish the one-shot wait metric; DRAINED is terminal and never reports running time. */
    fun enterDrained() {
        synchronized(lock) {
            if (stopPhase == RecorderWritePhase.DRAINED) return
            val now = nanoTime.getAsLong()
            if (stopPhase == RecorderWritePhase.DRAIN_WAIT) accrueStopLocked(now)
            stopPhase = RecorderWritePhase.DRAINED
            stopStartedAtNs = 0L
            version++
        }
    }

    fun finishPhase() {
        synchronized(lock) {
            if (current == RecorderWritePhase.IDLE) return
            accrueLocked(nanoTime.getAsLong())
            current = RecorderWritePhase.IDLE
            startedAtNs = 0L
            version++
        }
    }

    fun reset() {
        synchronized(lock) {
            counts.fill(0L)
            totalsNs.fill(0L)
            maximaNs.fill(0L)
            current = RecorderWritePhase.IDLE
            startedAtNs = 0L
            stopPhase = null
            stopStartedAtNs = 0L
            version++
        }
    }

    fun snapshot(): RecorderWritePhaseSnapshot {
        val observedVersion: Long
        val observedCurrent: RecorderWritePhase
        val observedStartedAtNs: Long?
        val countsCopy: LongArray
        val totalsCopy: LongArray
        val maximaCopy: LongArray
        synchronized(lock) {
            observedVersion = version
            observedCurrent = when {
                current != RecorderWritePhase.IDLE -> current
                else -> stopPhase ?: RecorderWritePhase.IDLE
            }
            observedStartedAtNs = when {
                current != RecorderWritePhase.IDLE -> startedAtNs
                stopPhase == RecorderWritePhase.DRAIN_WAIT -> stopStartedAtNs
                else -> null
            }
            countsCopy = counts.copyOf()
            totalsCopy = totalsNs.copyOf()
            maximaCopy = maximaNs.copyOf()
        }
        val now = nanoTime.getAsLong()
        val ownerCandidate = if (observedCurrent == RecorderWritePhase.WRITE_GATE_WAIT) gateOwner() else null
        // A gate waiter can acquire (or time out) while the sampler reads the owner. Never attach a
        // later holder's label to an older WAIT snapshot.
        val coherentOwner = if (version == observedVersion) ownerCandidate else null
        val durations = RecorderWritePhase.entries.asSequence()
            .filter { it != RecorderWritePhase.IDLE }
            .mapNotNull { phase ->
                val index = phase.ordinal
                if (countsCopy[index] == 0L) null else phase to RecorderPhaseDuration(
                    count = countsCopy[index],
                    totalMs = TimeUnit.NANOSECONDS.toMillis(totalsCopy[index]),
                    maxMs = TimeUnit.NANOSECONDS.toMillis(maximaCopy[index]),
                )
            }.toMap()
        return RecorderWritePhaseSnapshot(
            current = observedCurrent,
            activeMs = observedStartedAtNs?.let { TimeUnit.NANOSECONDS.toMillis((now - it).coerceAtLeast(0L)) },
            durations = durations,
            gateOwner = coherentOwner,
        )
    }

    /** Caller holds [lock]. */
    private fun accrueLocked(now: Long) {
        val phase = current
        if (phase == RecorderWritePhase.IDLE) return
        recordLocked(phase, (now - startedAtNs).coerceAtLeast(0L))
    }

    /** Caller holds [lock]. */
    private fun accrueStopLocked(now: Long) {
        recordLocked(RecorderWritePhase.DRAIN_WAIT, (now - stopStartedAtNs).coerceAtLeast(0L))
    }

    /** Caller holds [lock]. */
    private fun recordLocked(phase: RecorderWritePhase, elapsed: Long) {
        val index = phase.ordinal
        if (counts[index] != Long.MAX_VALUE) counts[index]++
        totalsNs[index] = if (Long.MAX_VALUE - totalsNs[index] < elapsed) Long.MAX_VALUE else totalsNs[index] + elapsed
        if (elapsed > maximaNs[index]) maximaNs[index] = elapsed
    }
}

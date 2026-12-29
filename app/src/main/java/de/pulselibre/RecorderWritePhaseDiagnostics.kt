package de.pulselibre

import java.util.concurrent.atomic.AtomicReference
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
 * One lock-free, bounded phase recorder per recorder service. Transitions use a CAS over a fixed-size
 * enum-indexed array; sampling reads one immutable state and never waits on the writer thread.
 */
internal class RecorderWritePhaseTracker(
    private val nanoTime: () -> Long = System::nanoTime,
    private val gateOwner: () -> CoordinatedWriteKind? = CirqaSqliteWriteGate::activeOwner,
) {
    private data class State(
        val current: RecorderWritePhase,
        val startedAtNs: Long?,
        val counts: LongArray,
        val totalsNs: LongArray,
        val maximaNs: LongArray,
    )

    private val state = AtomicReference(
        State(RecorderWritePhase.IDLE, null, LongArray(RecorderWritePhase.entries.size),
            LongArray(RecorderWritePhase.entries.size), LongArray(RecorderWritePhase.entries.size))
    )

    fun enter(next: RecorderWritePhase) {
        if (next == RecorderWritePhase.IDLE) {
            finishPhase()
            return
        }
        while (true) {
            val old = state.get()
            val now = nanoTime()
            val counts = old.counts.copyOf()
            val totals = old.totalsNs.copyOf()
            val maxima = old.maximaNs.copyOf()
            accrue(old, now, counts, totals, maxima)
            val nextState = State(next, now, counts, totals, maxima)
            if (state.compareAndSet(old, nextState)) return
        }
    }

    fun finishPhase() {
        while (true) {
            val old = state.get()
            if (old.current == RecorderWritePhase.IDLE) return
            val now = nanoTime()
            val counts = old.counts.copyOf()
            val totals = old.totalsNs.copyOf()
            val maxima = old.maximaNs.copyOf()
            accrue(old, now, counts, totals, maxima)
            if (state.compareAndSet(old, State(RecorderWritePhase.IDLE, null, counts, totals, maxima))) return
        }
    }

    fun reset() {
        state.set(State(RecorderWritePhase.IDLE, null, LongArray(RecorderWritePhase.entries.size),
            LongArray(RecorderWritePhase.entries.size), LongArray(RecorderWritePhase.entries.size)))
    }

    fun snapshot(): RecorderWritePhaseSnapshot {
        val current = state.get()
        val now = nanoTime()
        val ownerCandidate = if (current.current == RecorderWritePhase.WRITE_GATE_WAIT) gateOwner() else null
        // A gate waiter can acquire (or time out) while the sampler reads the owner. Never attach a
        // later holder's label to an older WAIT snapshot.
        val coherentOwner = if (state.get() === current) ownerCandidate else null
        val durations = RecorderWritePhase.entries.asSequence()
            .filter { it != RecorderWritePhase.IDLE }
            .mapNotNull { phase ->
                val index = phase.ordinal
                if (current.counts[index] == 0L) null else phase to RecorderPhaseDuration(
                    count = current.counts[index],
                    totalMs = TimeUnit.NANOSECONDS.toMillis(current.totalsNs[index]),
                    maxMs = TimeUnit.NANOSECONDS.toMillis(current.maximaNs[index]),
                )
            }.toMap()
        return RecorderWritePhaseSnapshot(
            current = current.current,
            activeMs = current.startedAtNs?.let { TimeUnit.NANOSECONDS.toMillis((now - it).coerceAtLeast(0L)) },
            durations = durations,
            gateOwner = coherentOwner,
        )
    }

    private fun accrue(old: State, now: Long, counts: LongArray, totals: LongArray, maxima: LongArray) {
        val phase = old.current
        val started = old.startedAtNs
        if (phase == RecorderWritePhase.IDLE || started == null) return
        val elapsed = (now - started).coerceAtLeast(0L)
        val index = phase.ordinal
        counts[index] = if (counts[index] == Long.MAX_VALUE) Long.MAX_VALUE else counts[index] + 1L
        totals[index] = (totals[index] + elapsed).coerceAtLeast(totals[index])
        maxima[index] = maxOf(maxima[index], elapsed)
    }
}

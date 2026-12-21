package de.pulselibre

import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Explicit outcome: only a task that confirms persistence may count as persisted. */
internal enum class LiveWriteOutcome {
    PERSISTED,
    NOT_PERSISTED,
}

/**
 * Bounded FIFO writer. The executor is only a scheduling resource; this class serializes
 * invocations even if an injected executor has multiple worker threads. Capacity includes
 * the active task and every accepted task waiting to run.
 */
internal class BoundedLiveWriteQueue(
    private val executor: ExecutorService = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(64),
    ),
    private val capacity: Int = 64,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    init { require(capacity > 0) { "Queue capacity must be positive" } }

    data class SubmitResult(val accepted: Boolean, val rejectedCount: Long)
    data class Snapshot(
        val inFlight: Int,
        val oldestAgeMs: Long?,
        /** Task bodies that returned or threw; executor-level rejections are not finished tasks. */
        val finished: Long,
        /** Explicit `PERSISTED` outcomes only. */
        val persisted: Long,
        /** Task bodies returning `NOT_PERSISTED` or throwing. */
        val failed: Long,
        val totalTaskLatencyMs: Long,
        val maxTaskLatencyMs: Long,
        /** Admission or executor scheduling rejections; never counted as persisted. */
        val rejected: Long,
    )

    private data class PendingTask(val id: Long, val submittedAtNs: Long, val task: () -> LiveWriteOutcome)

    private val monitor = Any()
    private val pending = ArrayDeque<PendingTask>()
    private val acceptedAtNs = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val nextTaskId = AtomicLong(0)
    private val finished = AtomicLong(0)
    private val persisted = AtomicLong(0)
    private val failed = AtomicLong(0)
    private val rejected = AtomicLong(0)
    private val totalTaskLatencyNs = AtomicLong(0)
    private val maxTaskLatencyNs = AtomicLong(0)
    private var inFlight = 0
    private var taskRunning = false
    private var accepting = true
    private var shutdownRequested = false

    fun submit(task: () -> LiveWriteOutcome): SubmitResult {
        var first: PendingTask? = null
        synchronized(monitor) {
            if (!accepting || inFlight >= capacity) return reject()
            val id = nextTaskId.incrementAndGet()
            val submittedAt = nanoTime()
            val queuedTask = PendingTask(id, submittedAt, task)
            inFlight++
            acceptedAtNs[id] = submittedAt
            pending.addLast(queuedTask)
            if (!taskRunning) {
                taskRunning = true
                first = pending.removeFirst()
            }
        }

        val firstWasScheduled = first?.let(::dispatch) ?: true
        return if (!firstWasScheduled) {
            SubmitResult(accepted = false, rejectedCount = rejected.get())
        } else {
            SubmitResult(accepted = true, rejectedCount = rejected.get())
        }
    }

    fun snapshot(nowNs: Long = nanoTime()): Snapshot {
        val oldest = acceptedAtNs.values.minOrNull()
        val currentInFlight = synchronized(monitor) { inFlight }
        return Snapshot(
            inFlight = currentInFlight,
            oldestAgeMs = oldest?.let { TimeUnit.NANOSECONDS.toMillis((nowNs - it).coerceAtLeast(0L)) },
            finished = finished.get(),
            persisted = persisted.get(),
            failed = failed.get(),
            totalTaskLatencyMs = TimeUnit.NANOSECONDS.toMillis(totalTaskLatencyNs.get()),
            maxTaskLatencyMs = TimeUnit.NANOSECONDS.toMillis(maxTaskLatencyNs.get()),
            rejected = rejected.get(),
        )
    }

    fun shutdown() {
        val shutDownNow = synchronized(monitor) {
            accepting = false
            shutdownRequested = true
            !taskRunning && pending.isEmpty()
        }
        if (shutDownNow) executor.shutdown()
    }

    private fun dispatch(task: PendingTask): Boolean = try {
        executor.execute { runTask(task) }
        true
    } catch (_: RejectedExecutionException) {
        rejected.incrementAndGet()
        release(task)
        false
    }

    private fun runTask(task: PendingTask) {
        var outcome = LiveWriteOutcome.NOT_PERSISTED
        var thrown: Throwable? = null
        try {
            outcome = task.task()
        } catch (failure: Throwable) {
            thrown = failure
        }
        val latencyNs = (nanoTime() - task.submittedAtNs).coerceAtLeast(0L)
        finished.incrementAndGet()
        when {
            thrown != null -> failed.incrementAndGet()
            outcome == LiveWriteOutcome.PERSISTED -> persisted.incrementAndGet()
            else -> failed.incrementAndGet()
        }
        totalTaskLatencyNs.addAndGet(latencyNs)
        maxTaskLatencyNs.accumulateAndGet(latencyNs) { current, value -> maxOf(current, value) }
        release(task)
        thrown?.let { throw it }
    }

    private fun release(task: PendingTask) {
        acceptedAtNs.remove(task.id)
        var next: PendingTask? = null
        var shutDownNow = false
        synchronized(monitor) {
            inFlight--
            if (pending.isNotEmpty()) {
                next = pending.removeFirst()
            } else {
                taskRunning = false
                shutDownNow = shutdownRequested
            }
        }
        if (shutDownNow) executor.shutdown()
        // A rejection releases its reservation and recursively schedules/rejects the next item.
        next?.let(::dispatch)
    }

    private fun reject(): SubmitResult {
        val count = rejected.incrementAndGet()
        return SubmitResult(accepted = false, rejectedCount = count)
    }
}

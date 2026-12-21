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

/** Terminal result for an accepted task, including failures from the backing executor. */
internal enum class LiveWriteTaskResult {
    PERSISTED,
    NOT_PERSISTED,
    FAILED,
    REJECTED,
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

    data class SubmitResult(
        val accepted: Boolean,
        val rejectedCount: Long,
        /** The task was terminally reported through `onComplete`; admission rejects have no task callback. */
        val completionReported: Boolean = false,
    )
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

    private data class PendingTask(
        val id: Long,
        val submittedAtNs: Long,
        val task: () -> LiveWriteOutcome,
        val onComplete: (LiveWriteTaskResult) -> Unit,
    )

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
    private val shutdownCallbacks = ArrayList<() -> Unit>()
    private var inFlight = 0
    private var taskRunning = false
    private var accepting = true
    private var shutdownRequested = false
    private var drained = false

    fun submit(
        onComplete: (LiveWriteTaskResult) -> Unit = {},
        task: () -> LiveWriteOutcome,
    ): SubmitResult {
        var first: PendingTask? = null
        synchronized(monitor) {
            if (!accepting || inFlight >= capacity) return reject()
            val id = nextTaskId.incrementAndGet()
            val submittedAt = nanoTime()
            val queuedTask = PendingTask(id, submittedAt, task, onComplete)
            inFlight++
            acceptedAtNs[id] = submittedAt
            pending.addLast(queuedTask)
            if (!taskRunning) {
                taskRunning = true
                first = pending.removeFirst()
            }
        }

        val firstWasScheduled = first?.let(::dispatchInOrder) ?: true
        return if (!firstWasScheduled) {
            SubmitResult(accepted = false, rejectedCount = rejected.get(), completionReported = true)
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

    fun shutdown(onDrained: () -> Unit = {}) {
        var callbacks: List<() -> Unit> = emptyList()
        val shutDownNow = synchronized(monitor) {
            if (drained) {
                callbacks = listOf(onDrained)
                return@synchronized false
            }
            shutdownCallbacks += onDrained
            accepting = false
            shutdownRequested = true
            if (inFlight == 0 && !taskRunning && pending.isEmpty()) {
                drained = true
                callbacks = shutdownCallbacks.toList()
                shutdownCallbacks.clear()
                true
            } else false
        }
        if (shutDownNow) executor.shutdown()
        notifyShutdownCallbacks(callbacks)
    }

    /**
     * Schedule tasks iteratively. A shut-down/rejecting backing executor must not recurse once per queued task.
     * Returns whether the task passed by the caller itself was scheduled.
     */
    private fun dispatchInOrder(first: PendingTask): Boolean {
        var current: PendingTask? = first
        var firstScheduled = false
        var firstAttempt = true
        while (current != null) {
            val task = current
            try {
                executor.execute { runTask(task) }
                if (firstAttempt) firstScheduled = true
                return firstScheduled
            } catch (_: RejectedExecutionException) {
                rejected.incrementAndGet()
                if (firstAttempt) firstScheduled = false
                current = complete(task, LiveWriteTaskResult.REJECTED)
            } finally {
                firstAttempt = false
            }
        }
        return firstScheduled
    }

    private fun runTask(task: PendingTask) {
        var threw = false
        val outcome = try {
            task.task()
        } catch (_: Throwable) {
            threw = true
            LiveWriteOutcome.NOT_PERSISTED
        }
        val latencyNs = (nanoTime() - task.submittedAtNs).coerceAtLeast(0L)
        finished.incrementAndGet()
        val result = when {
            threw -> {
                failed.incrementAndGet()
                LiveWriteTaskResult.FAILED
            }
            outcome == LiveWriteOutcome.PERSISTED -> {
                persisted.incrementAndGet()
                LiveWriteTaskResult.PERSISTED
            }
            else -> {
                failed.incrementAndGet()
                LiveWriteTaskResult.NOT_PERSISTED
            }
        }
        totalTaskLatencyNs.addAndGet(latencyNs)
        maxTaskLatencyNs.accumulateAndGet(latencyNs) { current, value -> maxOf(current, value) }
        complete(task, result)?.let(::dispatchInOrder)
    }

    private fun complete(task: PendingTask, result: LiveWriteTaskResult): PendingTask? {
        acceptedAtNs.remove(task.id)
        safelyNotify(task.onComplete, result)
        var next: PendingTask? = null
        var callbacks: List<() -> Unit> = emptyList()
        var shutDownNow = false
        synchronized(monitor) {
            inFlight--
            if (pending.isNotEmpty()) {
                next = pending.removeFirst()
            } else {
                taskRunning = false
                if (shutdownRequested) {
                    drained = true
                    shutDownNow = true
                    callbacks = shutdownCallbacks.toList()
                    shutdownCallbacks.clear()
                }
            }
        }
        if (shutDownNow) executor.shutdown()
        notifyShutdownCallbacks(callbacks)
        return next
    }

    private fun safelyNotify(callback: (LiveWriteTaskResult) -> Unit, result: LiveWriteTaskResult) {
        try {
            callback(result)
        } catch (_: Throwable) {
            // A reporting callback must not kill the serial writer or prevent queue drain.
        }
    }

    private fun notifyShutdownCallbacks(callbacks: List<() -> Unit>) {
        callbacks.forEach { callback ->
            try {
                callback()
            } catch (_: Throwable) {
                // Drain completion must continue even if an observer fails.
            }
        }
    }

    private fun reject(): SubmitResult {
        val count = rejected.incrementAndGet()
        return SubmitResult(accepted = false, rejectedCount = count)
    }
}

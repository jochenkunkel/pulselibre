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

    enum class AdmissionRejection {
        QUEUE_FULL,
        QUEUE_CLOSED,
    }

    data class SubmitResult(
        val accepted: Boolean,
        val rejectedCount: Long,
        /** The task was terminally reported through `onComplete`; admission rejects have no task callback. */
        val completionReported: Boolean = false,
        /** Why this task was rejected before admission. Null for accepted work or executor rejection. */
        val admissionRejection: AdmissionRejection? = null,
        /** Active plus waiting tasks at the exact admission decision. */
        val inFlightAtRejection: Int? = null,
        val capacityAtRejection: Int? = null,
    )
    data class Snapshot(
        val inFlight: Int,
        val accepting: Boolean,
        /** Maximum active-plus-waiting depth reached by this queue instance. */
        val peakInFlight: Int,
        val oldestAgeMs: Long?,
        /** Task bodies that returned or threw; executor-level rejections are not finished tasks. */
        val finished: Long,
        /** Explicit `PERSISTED` outcomes only. */
        val persisted: Long,
        /** Task bodies returning `NOT_PERSISTED` or throwing. */
        val failed: Long,
        val totalTaskLatencyMs: Long,
        val maxTaskLatencyMs: Long,
        /** Time from admission until the task began running. */
        val totalQueueWaitMs: Long,
        val maxQueueWaitMs: Long,
        /** Time inside task bodies, excluding queue wait. */
        val totalExecutionMs: Long,
        val maxExecutionMs: Long,
        /** Admission or executor scheduling rejections; never counted as persisted. */
        val rejected: Long,
        /** Work items accepted into this queue, including any rejected by its backing executor. */
        val admitted: Long,
        /** Admission rejections caused by capacity or shutdown. */
        val admissionRejected: Long,
        /** Work items admitted to this queue but rejected by its backing executor. */
        val executorRejected: Long,
        /** Callback time is separate from task execution and can delay the next FIFO task. */
        val totalCallbackMs: Long,
        val maxCallbackMs: Long,
        val callbackFailures: Long,
        /** Time spent in the event-line store call, separated from queue wait and callback work. */
        val totalStoreCallMs: Long,
        val maxStoreCallMs: Long,
        /** Known SQLite BUSY retry delay, measured inside CirqaLocalLog. */
        val totalBusyRetryWaitMs: Long,
        val maxBusyRetryWaitMs: Long,
        val busyRetries: Long,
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
    private val admitted = AtomicLong(0)
    private val admissionRejected = AtomicLong(0)
    private val executorRejected = AtomicLong(0)
    private val totalTaskLatencyNs = AtomicLong(0)
    private val maxTaskLatencyNs = AtomicLong(0)
    private val totalQueueWaitNs = AtomicLong(0)
    private val maxQueueWaitNs = AtomicLong(0)
    private val totalExecutionNs = AtomicLong(0)
    private val maxExecutionNs = AtomicLong(0)
    private val totalCallbackNs = AtomicLong(0)
    private val maxCallbackNs = AtomicLong(0)
    private val callbackFailures = AtomicLong(0)
    private val totalStoreCallNs = AtomicLong(0)
    private val maxStoreCallNs = AtomicLong(0)
    private val totalBusyRetryWaitNs = AtomicLong(0)
    private val maxBusyRetryWaitNs = AtomicLong(0)
    private val busyRetries = AtomicLong(0)
    private val peakInFlight = java.util.concurrent.atomic.AtomicInteger(0)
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
            if (!accepting) return reject(AdmissionRejection.QUEUE_CLOSED, inFlight)
            if (inFlight >= capacity) return reject(AdmissionRejection.QUEUE_FULL, inFlight)
            val id = nextTaskId.incrementAndGet()
            val submittedAt = nanoTime()
            val queuedTask = PendingTask(id, submittedAt, task, onComplete)
            inFlight++
            peakInFlight.accumulateAndGet(inFlight) { current, value -> maxOf(current, value) }
            acceptedAtNs[id] = submittedAt
            pending.addLast(queuedTask)
            admitted.incrementAndGet()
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
        val (currentInFlight, currentAccepting) = synchronized(monitor) { inFlight to accepting }
        return Snapshot(
            inFlight = currentInFlight,
            accepting = currentAccepting,
            peakInFlight = peakInFlight.get(),
            oldestAgeMs = oldest?.let { TimeUnit.NANOSECONDS.toMillis((nowNs - it).coerceAtLeast(0L)) },
            finished = finished.get(),
            persisted = persisted.get(),
            failed = failed.get(),
            totalTaskLatencyMs = TimeUnit.NANOSECONDS.toMillis(totalTaskLatencyNs.get()),
            maxTaskLatencyMs = TimeUnit.NANOSECONDS.toMillis(maxTaskLatencyNs.get()),
            totalQueueWaitMs = TimeUnit.NANOSECONDS.toMillis(totalQueueWaitNs.get()),
            maxQueueWaitMs = TimeUnit.NANOSECONDS.toMillis(maxQueueWaitNs.get()),
            totalExecutionMs = TimeUnit.NANOSECONDS.toMillis(totalExecutionNs.get()),
            maxExecutionMs = TimeUnit.NANOSECONDS.toMillis(maxExecutionNs.get()),
            rejected = rejected.get(),
            admitted = admitted.get(),
            admissionRejected = admissionRejected.get(),
            executorRejected = executorRejected.get(),
            totalCallbackMs = TimeUnit.NANOSECONDS.toMillis(totalCallbackNs.get()),
            maxCallbackMs = TimeUnit.NANOSECONDS.toMillis(maxCallbackNs.get()),
            callbackFailures = callbackFailures.get(),
            totalStoreCallMs = TimeUnit.NANOSECONDS.toMillis(totalStoreCallNs.get()),
            maxStoreCallMs = TimeUnit.NANOSECONDS.toMillis(maxStoreCallNs.get()),
            totalBusyRetryWaitMs = TimeUnit.NANOSECONDS.toMillis(totalBusyRetryWaitNs.get()),
            maxBusyRetryWaitMs = TimeUnit.NANOSECONDS.toMillis(maxBusyRetryWaitNs.get()),
            busyRetries = busyRetries.get(),
        )
    }

    /** Aggregate payload-free metrics from the backing store without adding a database or queue lock. */
    fun recordStoreMetrics(sqliteCallNs: Long, busyRetryWaitNs: Long, retries: Int) {
        val callNs = sqliteCallNs.coerceAtLeast(0L)
        val retryWaitNs = busyRetryWaitNs.coerceAtLeast(0L)
        totalStoreCallNs.addAndGet(callNs)
        maxStoreCallNs.accumulateAndGet(callNs) { current, value -> maxOf(current, value) }
        totalBusyRetryWaitNs.addAndGet(retryWaitNs)
        maxBusyRetryWaitNs.accumulateAndGet(retryWaitNs) { current, value -> maxOf(current, value) }
        busyRetries.addAndGet(retries.coerceAtLeast(0).toLong())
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
                executorRejected.incrementAndGet()
                if (firstAttempt) firstScheduled = false
                current = complete(task, LiveWriteTaskResult.REJECTED)
            } finally {
                firstAttempt = false
            }
        }
        return firstScheduled
    }

    private fun runTask(task: PendingTask) {
        val startedAtNs = nanoTime()
        val queueWaitNs = (startedAtNs - task.submittedAtNs).coerceAtLeast(0L)
        var threw = false
        val outcome = try {
            task.task()
        } catch (_: Throwable) {
            threw = true
            LiveWriteOutcome.NOT_PERSISTED
        }
        val finishedAtNs = nanoTime()
        val executionNs = (finishedAtNs - startedAtNs).coerceAtLeast(0L)
        val latencyNs = (finishedAtNs - task.submittedAtNs).coerceAtLeast(0L)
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
        totalQueueWaitNs.addAndGet(queueWaitNs)
        maxQueueWaitNs.accumulateAndGet(queueWaitNs) { current, value -> maxOf(current, value) }
        totalExecutionNs.addAndGet(executionNs)
        maxExecutionNs.accumulateAndGet(executionNs) { current, value -> maxOf(current, value) }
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
        val startedAtNs = nanoTime()
        try {
            callback(result)
        } catch (_: Throwable) {
            callbackFailures.incrementAndGet()
            // A reporting callback must not kill the serial writer or prevent queue drain.
        } finally {
            val durationNs = (nanoTime() - startedAtNs).coerceAtLeast(0L)
            totalCallbackNs.addAndGet(durationNs)
            maxCallbackNs.accumulateAndGet(durationNs) { current, value -> maxOf(current, value) }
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

    private fun reject(reason: AdmissionRejection, inFlightAtRejection: Int): SubmitResult {
        val count = rejected.incrementAndGet()
        admissionRejected.incrementAndGet()
        return SubmitResult(
            accepted = false,
            rejectedCount = count,
            admissionRejection = reason,
            inFlightAtRejection = inFlightAtRejection,
            capacityAtRejection = capacity,
        )
    }
}

package de.pulselibre

import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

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
        /** The bounded queue admitted the task before scheduling, even if the executor later rejected it. */
        val admittedToQueue: Boolean = accepted,
        /** True only when the backing executor rejected an already-admitted task. */
        val executorRejected: Boolean = false,
    )

    enum class ProcessingPhase { IDLE, DISPATCH, WRITER, CALLBACK, FINALIZING }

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
        /** Cumulative coherent counters are sampled under the same queue monitor as depth and active phase. */
        /** Tasks that passed capacity admission, including tasks the executor later rejected. */
        val admissionAccepted: Long,
        /** Admission rejections caused by capacity or shutdown. */
        val admissionRejected: Long,
        /** Work items admitted to this queue but rejected by its backing executor. */
        val executorRejected: Long,
        val sampledAtNs: Long,
        val phase: ProcessingPhase,
        /** Age from queue admission of the currently dispatched/writing/callback task. */
        val activeTaskAgeMs: Long?,
        /** Current phase duration, even before the operation completes and updates its maximum. */
        val activePhaseMs: Long?,
        val activeCallbackMs: Long?,
        /** Wall time inside the service's complete `CirqaLocalLog.append` call. */
        val activeStoreCallMs: Long?,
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
    private var nextTaskId = 0L
    private var finished = 0L
    private var persisted = 0L
    private var failed = 0L
    private var rejected = 0L
    private var admissionAccepted = 0L
    private var admissionRejected = 0L
    private var executorRejected = 0L
    private var totalTaskLatencyNs = 0L
    private var maxTaskLatencyNs = 0L
    private var totalQueueWaitNs = 0L
    private var maxQueueWaitNs = 0L
    private var totalExecutionNs = 0L
    private var maxExecutionNs = 0L
    private var totalCallbackNs = 0L
    private var maxCallbackNs = 0L
    private var callbackFailures = 0L
    private var totalStoreCallNs = 0L
    private var maxStoreCallNs = 0L
    private var totalBusyRetryWaitNs = 0L
    private var maxBusyRetryWaitNs = 0L
    private var busyRetries = 0L
    private var peakInFlight = 0
    private val shutdownCallbacks = ArrayList<() -> Unit>()
    private var inFlight = 0
    private var taskRunning = false
    private var accepting = true
    private var shutdownRequested = false
    private var drained = false
    private var phase = ProcessingPhase.IDLE
    private var activeTaskSubmittedAtNs: Long? = null
    private var activePhaseStartedAtNs: Long? = null
    private var activeCallbackStartedAtNs: Long? = null
    private var activeStoreCallStartedAtNs: Long? = null

    fun submit(
        onComplete: (LiveWriteTaskResult) -> Unit = {},
        task: () -> LiveWriteOutcome,
    ): SubmitResult {
        var first: PendingTask? = null
        synchronized(monitor) {
            if (!accepting) return reject(AdmissionRejection.QUEUE_CLOSED, inFlight)
            if (inFlight >= capacity) return reject(AdmissionRejection.QUEUE_FULL, inFlight)
            val id = ++nextTaskId
            val submittedAt = nanoTime()
            val queuedTask = PendingTask(id, submittedAt, task, onComplete)
            inFlight++
            peakInFlight = maxOf(peakInFlight, inFlight)
            acceptedAtNs[id] = submittedAt
            pending.addLast(queuedTask)
            admissionAccepted++
            if (!taskRunning) {
                taskRunning = true
                first = pending.removeFirst()
                activeTaskSubmittedAtNs = queuedTask.submittedAtNs
                phase = ProcessingPhase.DISPATCH
                activePhaseStartedAtNs = submittedAt
            }
        }

        val firstWasScheduled = first?.let(::dispatchInOrder) ?: true
        return if (!firstWasScheduled) {
            SubmitResult(
                accepted = false,
                rejectedCount = snapshot().rejected,
                completionReported = true,
                admittedToQueue = true,
                executorRejected = true,
            )
        } else {
            SubmitResult(accepted = true, rejectedCount = snapshot().rejected, admittedToQueue = true)
        }
    }

    fun snapshot(nowNs: Long = nanoTime()): Snapshot = synchronized(monitor) {
        val oldest = acceptedAtNs.values.minOrNull()
        val activeSubmitted = activeTaskSubmittedAtNs
        val phaseStarted = activePhaseStartedAtNs
        val callbackStarted = activeCallbackStartedAtNs
        val storeStarted = activeStoreCallStartedAtNs
        Snapshot(
            inFlight = inFlight,
            accepting = accepting,
            peakInFlight = peakInFlight,
            oldestAgeMs = oldest?.let { TimeUnit.NANOSECONDS.toMillis((nowNs - it).coerceAtLeast(0L)) },
            finished = finished,
            persisted = persisted,
            failed = failed,
            totalTaskLatencyMs = TimeUnit.NANOSECONDS.toMillis(totalTaskLatencyNs),
            maxTaskLatencyMs = TimeUnit.NANOSECONDS.toMillis(maxTaskLatencyNs),
            totalQueueWaitMs = TimeUnit.NANOSECONDS.toMillis(totalQueueWaitNs),
            maxQueueWaitMs = TimeUnit.NANOSECONDS.toMillis(maxQueueWaitNs),
            totalExecutionMs = TimeUnit.NANOSECONDS.toMillis(totalExecutionNs),
            maxExecutionMs = TimeUnit.NANOSECONDS.toMillis(maxExecutionNs),
            rejected = rejected,
            admissionAccepted = admissionAccepted,
            admissionRejected = admissionRejected,
            executorRejected = executorRejected,
            totalCallbackMs = TimeUnit.NANOSECONDS.toMillis(totalCallbackNs),
            maxCallbackMs = TimeUnit.NANOSECONDS.toMillis(maxCallbackNs),
            callbackFailures = callbackFailures,
            totalStoreCallMs = TimeUnit.NANOSECONDS.toMillis(totalStoreCallNs),
            maxStoreCallMs = TimeUnit.NANOSECONDS.toMillis(maxStoreCallNs),
            totalBusyRetryWaitMs = TimeUnit.NANOSECONDS.toMillis(totalBusyRetryWaitNs),
            maxBusyRetryWaitMs = TimeUnit.NANOSECONDS.toMillis(maxBusyRetryWaitNs),
            busyRetries = busyRetries,
            sampledAtNs = nowNs,
            phase = phase,
            activeTaskAgeMs = activeSubmitted?.let { TimeUnit.NANOSECONDS.toMillis((nowNs - it).coerceAtLeast(0L)) },
            activePhaseMs = phaseStarted?.let { TimeUnit.NANOSECONDS.toMillis((nowNs - it).coerceAtLeast(0L)) },
            activeCallbackMs = callbackStarted?.let { TimeUnit.NANOSECONDS.toMillis((nowNs - it).coerceAtLeast(0L)) },
            activeStoreCallMs = storeStarted?.let { TimeUnit.NANOSECONDS.toMillis((nowNs - it).coerceAtLeast(0L)) },
        )
    }

    /** Aggregate payload-free metrics from the backing store without adding a database or queue lock. */
    fun recordStoreMetrics(sqliteCallNs: Long, busyRetryWaitNs: Long, retries: Int) {
        val callNs = sqliteCallNs.coerceAtLeast(0L)
        val retryWaitNs = busyRetryWaitNs.coerceAtLeast(0L)
        synchronized(monitor) {
            totalStoreCallNs += callNs
            maxStoreCallNs = maxOf(maxStoreCallNs, callNs)
            totalBusyRetryWaitNs += retryWaitNs
            maxBusyRetryWaitNs = maxOf(maxBusyRetryWaitNs, retryWaitNs)
            busyRetries += retries.coerceAtLeast(0).toLong()
        }
    }

    /** Marks the actual store call while it is in progress; only the queue monitor is held for these timestamps. */
    fun beginStoreCall() = synchronized(monitor) { activeStoreCallStartedAtNs = nanoTime() }

    fun endStoreCall() = synchronized(monitor) { activeStoreCallStartedAtNs = null }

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
                synchronized(monitor) {
                    rejected++
                    executorRejected++
                }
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
        synchronized(monitor) {
            activeTaskSubmittedAtNs = task.submittedAtNs
            phase = ProcessingPhase.WRITER
            activePhaseStartedAtNs = startedAtNs
            activeCallbackStartedAtNs = null
        }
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
        val result = when {
            threw -> {
                LiveWriteTaskResult.FAILED
            }
            outcome == LiveWriteOutcome.PERSISTED -> {
                LiveWriteTaskResult.PERSISTED
            }
            else -> {
                LiveWriteTaskResult.NOT_PERSISTED
            }
        }
        synchronized(monitor) {
            finished++
            if (result == LiveWriteTaskResult.PERSISTED) persisted++ else failed++
            totalTaskLatencyNs += latencyNs
            maxTaskLatencyNs = maxOf(maxTaskLatencyNs, latencyNs)
            totalQueueWaitNs += queueWaitNs
            maxQueueWaitNs = maxOf(maxQueueWaitNs, queueWaitNs)
            totalExecutionNs += executionNs
            maxExecutionNs = maxOf(maxExecutionNs, executionNs)
        }
        complete(task, result)?.let(::dispatchInOrder)
    }

    private fun complete(task: PendingTask, result: LiveWriteTaskResult): PendingTask? {
        safelyNotify(task.onComplete, result)
        var next: PendingTask? = null
        var callbacks: List<() -> Unit> = emptyList()
        var shutDownNow = false
        synchronized(monitor) {
            acceptedAtNs.remove(task.id)
            inFlight--
            if (pending.isNotEmpty()) {
                next = pending.removeFirst()
                activeTaskSubmittedAtNs = next?.submittedAtNs
                phase = ProcessingPhase.DISPATCH
                activePhaseStartedAtNs = nanoTime()
                activeCallbackStartedAtNs = null
            } else {
                taskRunning = false
                activeTaskSubmittedAtNs = null
                activePhaseStartedAtNs = null
                activeCallbackStartedAtNs = null
                activeStoreCallStartedAtNs = null
                phase = ProcessingPhase.IDLE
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
        synchronized(monitor) {
            phase = ProcessingPhase.CALLBACK
            activePhaseStartedAtNs = startedAtNs
            activeCallbackStartedAtNs = startedAtNs
        }
        try {
            callback(result)
        } catch (_: Throwable) {
            synchronized(monitor) { callbackFailures++ }
            // A reporting callback must not kill the serial writer or prevent queue drain.
        } finally {
            val durationNs = (nanoTime() - startedAtNs).coerceAtLeast(0L)
            synchronized(monitor) {
                totalCallbackNs += durationNs
                maxCallbackNs = maxOf(maxCallbackNs, durationNs)
                activeCallbackStartedAtNs = null
                phase = ProcessingPhase.FINALIZING
                activePhaseStartedAtNs = nanoTime()
            }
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
        rejected++
        admissionRejected++
        return SubmitResult(
            accepted = false,
            rejectedCount = rejected,
            admissionRejection = reason,
            inFlightAtRejection = inFlightAtRejection,
            capacityAtRejection = capacity,
        )
    }
}

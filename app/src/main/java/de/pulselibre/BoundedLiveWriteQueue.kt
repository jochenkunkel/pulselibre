package de.pulselibre

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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

    /** Capacity bounds every accepted task that has not completed, including the active task. */
    data class SubmitResult(val accepted: Boolean, val rejectedCount: Long)
    data class Snapshot(
        val inFlight: Int,
        val oldestAgeMs: Long?,
        val completed: Long,
        val totalCompletionLatencyMs: Long,
        val maxCompletionLatencyMs: Long,
        val rejected: Long,
    )

    private val queued = AtomicInteger(0)
    private val rejected = AtomicLong(0)
    private val completed = AtomicLong(0)
    private val totalCompletionLatencyNs = AtomicLong(0)
    private val maxCompletionLatencyNs = AtomicLong(0)
    private val nextTaskId = AtomicLong(0)
    private val acceptedAtNs = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    @Volatile private var accepting = true

    fun submit(task: () -> Unit): SubmitResult {
        while (true) {
            if (!accepting) return reject()
            val current = queued.get()
            if (current >= capacity) {
                return reject()
            }
            if (queued.compareAndSet(current, current + 1)) break
        }
        val taskId = nextTaskId.incrementAndGet()
        val submittedAt = nanoTime()
        acceptedAtNs[taskId] = submittedAt
        // Shutdown and admission race: if shutdown won after our first check, release the reservation.
        if (!accepting) {
            queued.decrementAndGet()
            acceptedAtNs.remove(taskId)
            return reject()
        }
        return try {
            executor.execute {
                try {
                    task()
                } finally {
                    acceptedAtNs.remove(taskId)
                    val latencyNs = (nanoTime() - submittedAt).coerceAtLeast(0L)
                    completed.incrementAndGet()
                    totalCompletionLatencyNs.addAndGet(latencyNs)
                    maxCompletionLatencyNs.accumulateAndGet(latencyNs) { current, value -> maxOf(current, value) }
                    queued.decrementAndGet()
                }
            }
            SubmitResult(accepted = true, rejectedCount = rejected.get())
        } catch (_: RejectedExecutionException) {
            queued.decrementAndGet()
            acceptedAtNs.remove(taskId)
            reject()
        }
    }

    fun snapshot(nowNs: Long = nanoTime()): Snapshot {
        val oldest = acceptedAtNs.values.minOrNull()
        return Snapshot(
            inFlight = queued.get(),
            oldestAgeMs = oldest?.let { TimeUnit.NANOSECONDS.toMillis((nowNs - it).coerceAtLeast(0L)) },
            completed = completed.get(),
            totalCompletionLatencyMs = TimeUnit.NANOSECONDS.toMillis(totalCompletionLatencyNs.get()),
            maxCompletionLatencyMs = TimeUnit.NANOSECONDS.toMillis(maxCompletionLatencyNs.get()),
            rejected = rejected.get(),
        )
    }

    private fun reject(): SubmitResult {
        val count = rejected.incrementAndGet()
        return SubmitResult(accepted = false, rejectedCount = count)
    }

    fun shutdown() {
        accepting = false
        executor.shutdown()
    }
}

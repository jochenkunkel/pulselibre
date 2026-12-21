package de.pulselibre

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class BoundedLiveWriteQueue(
    private val executor: ExecutorService = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(64),
    ),
    private val capacity: Int = 64,
) {
    /** Capacity bounds every accepted task that has not completed, including the active task. */
    data class SubmitResult(val accepted: Boolean, val droppedCount: Int = 0)

    private val queued = AtomicInteger(0)
    private val dropped = AtomicInteger(0)
    @Volatile private var accepting = true

    fun submit(task: () -> Unit): SubmitResult {
        while (true) {
            if (!accepting) return SubmitResult(accepted = false, droppedCount = dropped.get())
            val current = queued.get()
            if (current >= capacity) {
                return SubmitResult(accepted = false, droppedCount = dropped.incrementAndGet())
            }
            if (queued.compareAndSet(current, current + 1)) break
        }
        // Shutdown and admission race: if shutdown won after our first check, release the reservation.
        if (!accepting) {
            queued.decrementAndGet()
            return SubmitResult(accepted = false, droppedCount = dropped.get())
        }
        return try {
            executor.execute {
                try {
                    task()
                } finally {
                    queued.decrementAndGet()
                }
            }
            SubmitResult(accepted = true, droppedCount = dropped.get())
        } catch (_: RejectedExecutionException) {
            queued.decrementAndGet()
            SubmitResult(accepted = false, droppedCount = dropped.incrementAndGet())
        }
    }

    fun shutdown() {
        accepting = false
        executor.shutdown()
    }
}

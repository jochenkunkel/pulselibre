package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class BoundedLiveWriteQueueTest {
    @Test
    fun serializesFifoTasksOnInjectedMultiThreadExecutorAndSnapshotsAfterTermination() {
        val executor = Executors.newFixedThreadPool(3)
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 3)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(3)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val seen = Collections.synchronizedList(mutableListOf<Int>())
        try {
            val first = queue.submit {
                val count = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, count) }
                started.countDown()
                release.await()
                seen += 1
                active.decrementAndGet()
                completed.countDown()
                LiveWriteOutcome.PERSISTED
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val second = queue.submit {
                val count = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, count) }
                seen += 2
                active.decrementAndGet()
                completed.countDown()
                LiveWriteOutcome.PERSISTED
            }
            val third = queue.submit {
                val count = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, count) }
                seen += 3
                active.decrementAndGet()
                completed.countDown()
                LiveWriteOutcome.PERSISTED
            }

            assertTrue(first.accepted)
            assertTrue(second.accepted)
            assertTrue(third.accepted)
            assertEquals(3, queue.snapshot().inFlight)
            release.countDown()
            assertTrue(completed.await(2, TimeUnit.SECONDS))
            queue.shutdown()
            assertTrue("executor did not drain", executor.awaitTermination(2, TimeUnit.SECONDS))

            val snapshot = queue.snapshot()
            assertEquals(listOf(1, 2, 3), seen)
            assertEquals(1, maxActive.get())
            assertEquals(0, snapshot.inFlight)
            assertEquals(3L, snapshot.finished)
            assertEquals(3L, snapshot.persisted)
            assertEquals(0L, snapshot.failed)
            assertEquals(3L, snapshot.admissionAccepted)
            assertEquals(0L, snapshot.admissionRejected)
            assertEquals(0L, snapshot.executorRejected)
            assertTrue(snapshot.totalTaskLatencyMs >= snapshot.maxTaskLatencyMs)
            assertTrue(snapshot.totalQueueWaitMs >= snapshot.maxQueueWaitMs)
            assertTrue(snapshot.totalExecutionMs >= snapshot.maxExecutionMs)
        } finally {
            release.countDown()
            queue.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun snapshotSeparatesQueueWaitFromExecutionTime() {
        val executor = DirectExecutor()
        val clock = AtomicLong(0L)
        val queue = BoundedLiveWriteQueue(
            executor = executor,
            capacity = 1,
            nanoTime = { clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1)) },
        )
        try {
            assertTrue(queue.submit { LiveWriteOutcome.PERSISTED }.accepted)
            val snapshot = queue.snapshot()
            assertEquals(1L, snapshot.totalQueueWaitMs)
            assertEquals(1L, snapshot.maxQueueWaitMs)
            assertEquals(1L, snapshot.totalExecutionMs)
            assertEquals(1L, snapshot.maxExecutionMs)
            assertEquals(2L, snapshot.totalTaskLatencyMs)
            assertEquals(2L, snapshot.maxTaskLatencyMs)
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun snapshotSeparatesCallbackDurationAndCountsCallbackFailuresWithoutChangingWriteOutcome() {
        val executor = DirectExecutor()
        val clock = AtomicLong(0L)
        val queue = BoundedLiveWriteQueue(
            executor = executor,
            capacity = 2,
            nanoTime = { clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1)) },
        )
        try {
            assertTrue(queue.submit(onComplete = { throw IllegalStateException("synthetic callback failure") }) {
                LiveWriteOutcome.PERSISTED
            }.accepted)
            assertTrue(queue.submit { LiveWriteOutcome.NOT_PERSISTED }.accepted)

            val snapshot = queue.snapshot()
            assertEquals(2L, snapshot.admissionAccepted)
            assertEquals(2L, snapshot.finished)
            assertEquals(1L, snapshot.persisted)
            assertEquals(1L, snapshot.failed)
            assertEquals(2L, snapshot.totalCallbackMs)
            assertEquals(1L, snapshot.maxCallbackMs)
            assertEquals(1L, snapshot.callbackFailures)
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun snapshotKeepsBlockedCompletionCallbackInFlightAndReportsItsLiveAge() {
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 2)
        val callbackStarted = CountDownLatch(1)
        val callbackRelease = CountDownLatch(1)
        val secondCompleted = CountDownLatch(1)
        try {
            assertTrue(queue.submit(onComplete = {
                callbackStarted.countDown()
                callbackRelease.await()
            }) { LiveWriteOutcome.PERSISTED }.accepted)
            assertTrue("completion callback did not start", callbackStarted.await(2, TimeUnit.SECONDS))
            assertTrue(queue.submit { secondCompleted.countDown(); LiveWriteOutcome.PERSISTED }.accepted)
            Thread.sleep(15)

            val duringCallback = queue.snapshot()
            assertEquals(2, duringCallback.inFlight)
            assertEquals(BoundedLiveWriteQueue.ProcessingPhase.CALLBACK, duringCallback.phase)
            assertTrue("oldest accepted task must include the blocked callback", (duringCallback.oldestAgeMs ?: 0L) > 0L)
            assertTrue("active callback duration must be visible", (duringCallback.activeCallbackMs ?: 0L) > 0L)
            assertTrue("active task age must be visible", (duringCallback.activeTaskAgeMs ?: 0L) > 0L)

            val rejected = queue.submit { LiveWriteOutcome.PERSISTED }
            assertFalse(rejected.accepted)
            assertEquals("admission depth is captured exactly at rejection", 2, rejected.inFlightAtRejection)
            assertEquals(2, queue.snapshot().inFlight)

            callbackRelease.countDown()
            assertTrue("queued work should run after the callback returns", secondCompleted.await(2, TimeUnit.SECONDS))
            queue.shutdown()
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
            val final = queue.snapshot()
            assertEquals(2L, final.admissionAccepted)
            assertEquals(2L, final.finished)
            assertEquals(2L, final.persisted)
            assertEquals(1L, final.admissionRejected)
            assertEquals(final.admissionAccepted, final.finished + final.executorRejected)
            assertEquals(final.rejected, final.admissionRejected + final.executorRejected)
            assertEquals(final.finished, final.persisted + final.failed)
        } finally {
            callbackRelease.countDown()
            queue.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun callbackStallsFrom100msTo15sRemainVisibleAndCapacityBoundaryIsQuantifiable() {
        val capacity = 64
        val expectedMaximumArrivalRates = mapOf(100L to 630.0, 500L to 126.0, 1_000L to 63.0, 5_000L to 12.6, 15_000L to 4.2)
        for ((stallMs, maxRateDuringStall) in expectedMaximumArrivalRates) {
            val executor = Executors.newSingleThreadExecutor()
            val queue = BoundedLiveWriteQueue(executor = executor, capacity = capacity)
            val callbackStarted = CountDownLatch(1)
            val callbackRelease = CountDownLatch(1)
            val drainReached = CountDownLatch(1)
            try {
                assertTrue(queue.submit(onComplete = {
                    callbackStarted.countDown()
                    callbackRelease.await()
                }) { LiveWriteOutcome.PERSISTED }.accepted)
                assertTrue("callback did not block for ${stallMs}ms case", callbackStarted.await(2, TimeUnit.SECONDS))
                Thread.sleep(stallMs)
                val live = queue.snapshot()
                assertEquals("callback phase for ${stallMs}ms case", BoundedLiveWriteQueue.ProcessingPhase.CALLBACK, live.phase)
                assertTrue("live callback time missing for ${stallMs}ms case: ${live.activeCallbackMs}",
                    (live.activeCallbackMs ?: 0L) >= stallMs * 0.8)
                assertEquals("accepted callback remains capacity-accounted", 1, live.inFlight)

                val available = capacity - live.inFlight
                repeat(available) {
                    assertTrue("available capacity should accept task for ${stallMs}ms case",
                        queue.submit { drainReached.countDown(); LiveWriteOutcome.PERSISTED }.accepted)
                }
                val rejected = queue.submit { LiveWriteOutcome.PERSISTED }
                assertFalse("next task must be explicitly rejected at the bound", rejected.accepted)
                assertEquals(capacity, rejected.inFlightAtRejection)
                assertEquals(maxRateDuringStall, (capacity - 1) / (stallMs / 1_000.0), 0.001)

                callbackRelease.countDown()
                assertTrue("accepted queued work must drain", drainReached.await(5, TimeUnit.SECONDS))
                queue.shutdown()
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
                assertEquals(capacity.toLong(), queue.snapshot().persisted)
                assertEquals(1L, queue.snapshot().admissionRejected)
            } finally {
                callbackRelease.countDown()
                queue.shutdown()
                executor.awaitTermination(5, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun backlogAboveSoftHealthLine8DuringSlowStoreStaysCapacityBoundedAndLosesNothing() {
        val capacity = 64
        val softHealthLine = 8
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = capacity)
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val lastTaskDone = CountDownLatch(1)
        val persisted = AtomicInteger()
        try {
            assertTrue(queue.submit(onComplete = {
                if (it == LiveWriteTaskResult.PERSISTED) persisted.incrementAndGet()
            }) {
                writerEntered.countDown()
                releaseWriter.await(2, TimeUnit.SECONDS)
                LiveWriteOutcome.PERSISTED
            }.accepted)
            assertTrue("writer must be blocked before submitting backlog", writerEntered.await(2, TimeUnit.SECONDS))
            // Deterministic model of the failed 20-Hz burst: one slow store call while nine
            // follow-up tasks arrive -> 10 in flight. This exceeds the former soft line 8 but is
            // far below the product capacity and every accepted task still persists.
            repeat(9) { index ->
                assertTrue(queue.submit(onComplete = {
                    if (it == LiveWriteTaskResult.PERSISTED) persisted.incrementAndGet()
                }) {
                    if (index == 8) lastTaskDone.countDown()
                    LiveWriteOutcome.PERSISTED
                }.accepted)
            }
            val blocked = queue.snapshot()
            assertEquals(10, blocked.inFlight)
            assertEquals(10, blocked.peakInFlight)
            assertTrue("slow store backlog can legitimately exceed soft health line", blocked.peakInFlight > softHealthLine)
            assertTrue("backlog must stay within capacity", blocked.peakInFlight <= capacity)

            releaseWriter.countDown()
            assertTrue("queued work must complete after slow writer releases", lastTaskDone.await(2, TimeUnit.SECONDS))
            queue.shutdown()
            assertTrue("executor must terminate", executor.awaitTermination(2, TimeUnit.SECONDS))
            val finalSnapshot = queue.snapshot()
            assertEquals(10L, finalSnapshot.persisted)
            assertEquals(0L, finalSnapshot.failed)
            assertEquals(0L, finalSnapshot.admissionRejected)
            assertEquals(0, finalSnapshot.inFlight)
            assertEquals(10, persisted.get())
        } finally {
            releaseWriter.countDown()
            queue.shutdown()
            executor.shutdownNow()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun snapshotReportsActiveWriterAndStoreCallBeforeTheyFinish() {
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 1)
        val storeStarted = CountDownLatch(1)
        val storeRelease = CountDownLatch(1)
        try {
            assertTrue(queue.submit {
                queue.beginStoreCall()
                storeStarted.countDown()
                try {
                    storeRelease.await()
                } finally {
                    queue.endStoreCall()
                }
                LiveWriteOutcome.PERSISTED
            }.accepted)
            assertTrue("synthetic store call did not start", storeStarted.await(2, TimeUnit.SECONDS))
            Thread.sleep(25)

            val duringWriter = queue.snapshot()
            assertEquals(BoundedLiveWriteQueue.ProcessingPhase.WRITER, duringWriter.phase)
            assertTrue("running writer duration must be visible", (duringWriter.activePhaseMs ?: 0L) >= 20L)
            assertTrue("active store call duration must be visible", (duringWriter.activeStoreCallMs ?: 0L) >= 20L)
            assertEquals(0L, duringWriter.maxExecutionMs)

            storeRelease.countDown()
            queue.shutdown()
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
            assertTrue(queue.snapshot().maxExecutionMs >= 20L)
        } finally {
            storeRelease.countDown()
            queue.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun storeMetricsAreAggregatedSeparatelyWithoutChangingQueueOutcomes() {
        val queue = BoundedLiveWriteQueue(executor = DirectExecutor(), capacity = 1)
        try {
            assertTrue(queue.submit { LiveWriteOutcome.PERSISTED }.accepted)
            queue.recordStoreMetrics(
                sqliteCallNs = TimeUnit.MILLISECONDS.toNanos(48),
                busyRetryWaitNs = TimeUnit.MILLISECONDS.toNanos(225),
                retries = 2,
            )

            val snapshot = queue.snapshot()
            assertEquals(1L, snapshot.persisted)
            assertEquals(48L, snapshot.totalStoreCallMs)
            assertEquals(48L, snapshot.maxStoreCallMs)
            assertEquals(225L, snapshot.totalBusyRetryWaitMs)
            assertEquals(225L, snapshot.maxBusyRetryWaitMs)
            assertEquals(2L, snapshot.busyRetries)
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun capacityIncludesActiveAndWaitingTasksAndRejectsWithoutBlocking() {
        val executor = Executors.newFixedThreadPool(3)
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 2)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        try {
            val first = queue.submit {
                started.countDown()
                release.await()
                LiveWriteOutcome.PERSISTED
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val second = queue.submit { secondDone.countDown(); LiveWriteOutcome.PERSISTED }
            val before = System.nanoTime()
            val third = queue.submit { LiveWriteOutcome.PERSISTED }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before)

            assertTrue(first.accepted)
            assertTrue(second.accepted)
            assertFalse(third.accepted)
            assertEquals(1L, third.rejectedCount)
            assertEquals(BoundedLiveWriteQueue.AdmissionRejection.QUEUE_FULL, third.admissionRejection)
            assertEquals(2, third.inFlightAtRejection)
            assertEquals(2, third.capacityAtRejection)
            assertEquals(2, queue.snapshot().inFlight)
            assertEquals(2, queue.snapshot().peakInFlight)
            assertEquals(1L, queue.snapshot().rejected)
            assertEquals(2L, queue.snapshot().admissionAccepted)
            assertEquals(1L, queue.snapshot().admissionRejected)
            assertEquals(0L, queue.snapshot().executorRejected)
            assertTrue("admission blocked caller for ${elapsedMs}ms", elapsedMs < 100)
            release.countDown()
            assertTrue(secondDone.await(2, TimeUnit.SECONDS))
            queue.shutdown()
            assertTrue("executor did not drain", executor.awaitTermination(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            queue.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun shutdownStopsAdmissionAndDrainsAcceptedTasksBeforeExecutorTermination() {
        val executor = Executors.newFixedThreadPool(2)
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 3)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(2)
        val seen = Collections.synchronizedList(mutableListOf<Int>())
        try {
            assertTrue(queue.submit {
                started.countDown()
                release.await()
                seen += 1
                completed.countDown()
                LiveWriteOutcome.PERSISTED
            }.accepted)
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertTrue(queue.submit {
                seen += 2
                completed.countDown()
                LiveWriteOutcome.PERSISTED
            }.accepted)

            queue.shutdown()
            val afterShutdown = queue.submit { seen += 3; LiveWriteOutcome.PERSISTED }
            assertFalse(afterShutdown.accepted)
            assertEquals(BoundedLiveWriteQueue.AdmissionRejection.QUEUE_CLOSED, afterShutdown.admissionRejection)
            assertEquals(2, afterShutdown.inFlightAtRejection)
            assertEquals(3, afterShutdown.capacityAtRejection)
            assertFalse(queue.snapshot().accepting)
            assertEquals(1L, afterShutdown.rejectedCount)
            release.countDown()
            assertTrue(completed.await(2, TimeUnit.SECONDS))
            assertTrue("executor did not drain", executor.awaitTermination(2, TimeUnit.SECONDS))

            val snapshot = queue.snapshot()
            assertEquals(listOf(1, 2), seen)
            assertEquals(0, snapshot.inFlight)
            assertEquals(2L, snapshot.persisted)
            assertEquals(0L, snapshot.failed)
            assertEquals(1L, snapshot.rejected)
        } finally {
            release.countDown()
            queue.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun taskFailureAndExplicitNotPersistedNeverCountAsPersisted() {
        val executor = Executors.newFixedThreadPool(2)
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 4)
        val done = CountDownLatch(4)
        val results = Collections.synchronizedList(mutableListOf<LiveWriteTaskResult>())
        try {
            assertTrue(queue.submit(onComplete = { results += it }) { done.countDown(); LiveWriteOutcome.PERSISTED }.accepted)
            assertTrue(queue.submit(onComplete = { results += it }) { done.countDown(); LiveWriteOutcome.NOT_PERSISTED }.accepted)
            assertTrue(queue.submit(onComplete = { results += it }) {
                done.countDown()
                throw IllegalStateException("synthetic persistence failure")
            }.accepted)
            assertTrue(queue.submit(onComplete = { results += it }) { done.countDown(); LiveWriteOutcome.PERSISTED }.accepted)
            assertTrue(done.await(2, TimeUnit.SECONDS))
            queue.shutdown()
            assertTrue("executor did not drain", executor.awaitTermination(2, TimeUnit.SECONDS))

            val snapshot = queue.snapshot()
            assertEquals(4L, snapshot.finished)
            assertEquals(2L, snapshot.persisted)
            assertEquals(2L, snapshot.failed)
            assertEquals(0L, snapshot.rejected)
            assertEquals(4, results.size)
            assertEquals(2, results.count { it == LiveWriteTaskResult.PERSISTED })
            assertEquals(1, results.count { it == LiveWriteTaskResult.NOT_PERSISTED })
            assertEquals(1, results.count { it == LiveWriteTaskResult.FAILED })
        } finally {
            queue.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun delayedBackingExecutorRejectionIsTerminallyReportedAndShutdownCompletesAfterDrain() {
        val executor = RejectAfterExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 3)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondResult = java.util.concurrent.atomic.AtomicReference<LiveWriteTaskResult?>()
        val drained = CountDownLatch(1)
        try {
            assertTrue(queue.submit {
                started.countDown()
                release.await()
                LiveWriteOutcome.PERSISTED
            }.accepted)
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertTrue(queue.submit(onComplete = { secondResult.set(it) }) { LiveWriteOutcome.PERSISTED }.accepted)
            executor.rejectNewTasks.set(true)
            queue.shutdown { drained.countDown() }
            release.countDown()

            assertTrue("queue drain callback was lost", drained.await(2, TimeUnit.SECONDS))
            assertTrue("executor did not terminate", executor.awaitTermination(2, TimeUnit.SECONDS))
            assertEquals(LiveWriteTaskResult.REJECTED, secondResult.get())
            assertEquals(1L, queue.snapshot().persisted)
            assertEquals(1L, queue.snapshot().rejected)
            assertEquals(2L, queue.snapshot().admissionAccepted)
            assertEquals(0L, queue.snapshot().admissionRejected)
            assertEquals(1L, queue.snapshot().executorRejected)
            assertEquals(0, queue.snapshot().inFlight)
        } finally {
            release.countDown()
            queue.shutdown()
            executor.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    private class RejectAfterExecutor : AbstractExecutorService() {
        private val delegate: ExecutorService = Executors.newSingleThreadExecutor()
        val rejectNewTasks = AtomicBoolean(false)
        override fun execute(command: Runnable) {
            if (rejectNewTasks.get()) throw RejectedExecutionException("test rejection after queue admission")
            delegate.execute(command)
        }
        override fun shutdown() = delegate.shutdown()
        override fun shutdownNow(): MutableList<Runnable> = delegate.shutdownNow()
        override fun isShutdown(): Boolean = delegate.isShutdown
        override fun isTerminated(): Boolean = delegate.isTerminated
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = delegate.awaitTermination(timeout, unit)
    }

    private class DirectExecutor : AbstractExecutorService() {
        private var stopped = false
        override fun execute(command: Runnable) {
            if (stopped) throw RejectedExecutionException("executor is shut down")
            command.run()
        }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> { stopped = true; return mutableListOf() }
        override fun isShutdown(): Boolean = stopped
        override fun isTerminated(): Boolean = stopped
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = stopped
    }

    @Test
    fun rejectedExecutorSubmissionIsNotFinishedOrPersisted() {
        val executor = Executors.newSingleThreadExecutor()
        executor.shutdown()
        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 1)

        val result = queue.submit { LiveWriteOutcome.PERSISTED }
        val snapshot = queue.snapshot()
        queue.shutdown()

        assertFalse(result.accepted)
        assertTrue(result.completionReported)
        assertTrue("executor rejection happens after bounded admission", result.admittedToQueue)
        assertTrue(result.executorRejected)
        assertEquals(1L, result.rejectedCount)
        assertEquals(0, snapshot.inFlight)
        assertEquals(0L, snapshot.finished)
        assertEquals(0L, snapshot.persisted)
        assertEquals(0L, snapshot.failed)
        assertEquals(1L, snapshot.rejected)
        assertEquals(1L, snapshot.admissionAccepted)
        assertEquals(0L, snapshot.admissionRejected)
        assertEquals(1L, snapshot.executorRejected)
    }

    @Test
    fun snapshotReportsOldestAcceptedTaskAge() {
        val executor = Executors.newSingleThreadExecutor()
        var now = 1_000_000_000L
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 1, nanoTime = { now })
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            assertTrue(queue.submit {
                started.countDown()
                release.await()
                LiveWriteOutcome.PERSISTED
            }.accepted)
            assertTrue(started.await(2, TimeUnit.SECONDS))

            now += TimeUnit.MILLISECONDS.toNanos(37)
            assertEquals(37L, queue.snapshot().oldestAgeMs)
        } finally {
            release.countDown()
            queue.shutdown()
            assertTrue("executor did not drain", executor.awaitTermination(2, TimeUnit.SECONDS))
        }
    }
}

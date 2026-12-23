package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Deterministic ownership/order tests for the R1 helper-reuse lifecycle; no real Android/SQLite needed. */
class RecorderHelperReuseLifecycleTest {
    private fun testLog(store: CirqaEventLineStore): CirqaLocalLog = CirqaLocalLog(
        store,
        lineBuilder = { type, fields ->
            "{\"type\":\"$type\"," + fields.entries.joinToString(",") { "\"${it.key}\":${it.value}" } + "}"
        },
    )

    private class RecordingHandle(
        private val insert: (String) -> Boolean = { true },
    ) : CirqaLineHandle {
        val events = Collections.synchronizedList(mutableListOf<String>())
        private val closes = AtomicInteger(0)
        override fun insertLine(line: String): Boolean {
            val ok = insert(line)
            if (ok) events += "persisted"
            return ok
        }
        override fun close() {
            events += "helper_closed_${closes.incrementAndGet()}"
        }
    }

    @Test
    fun drainThenCloseThenLeaseReleaseIsDeterministicAndClosePrecedesQuiescenceRelease() {
        val owner = Any()
        val lease = RestoreQuiescenceGate.beginWriter() ?: error("writer lease unavailable")
        assertTrue(RestoreQuiescenceGate.acquire(owner)) // restore holds exclusive ownership but waits for writer
        val handle = RecordingHandle()
        val store = CirqaDatabaseEventLineStore({ handle })
        val log = testLog(store)
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor, capacity = 4)
        val releaseFirst = CountDownLatch(1)
        val firstStarted = CountDownLatch(1)
        val order = Collections.synchronizedList(mutableListOf<String>())
        try {
            assertTrue(queue.submit {
                firstStarted.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS))
                log.append("reading", mapOf("bpm" to 70))
                order += "append"
                LiveWriteOutcome.PERSISTED
            }.accepted)
            assertTrue(queue.submit {
                log.append("reading", mapOf("bpm" to 71))
                order += "append"
                LiveWriteOutcome.PERSISTED
            }.accepted)
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))

            queue.shutdown {
                order += "drain_callback"
                store.close()
                order += "close"
                assertFalse("lease must still be held while close runs", RestoreQuiescenceGate.awaitWritersIdle(20L))
                lease.release()
                order += "lease_release"
            }
            assertFalse("admission must close before drain completes", queue.submit { LiveWriteOutcome.PERSISTED }.accepted)
            releaseFirst.countDown()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            RestoreQuiescenceGate.release(owner)

            assertEquals(listOf("append", "append", "drain_callback", "close", "lease_release"), order)
            assertEquals(1, store.openCount)
            assertEquals(1, store.closeCount)
            assertEquals(1, handle.events.count { it == "helper_closed_1" })
            assertEquals(2L, queue.snapshot().persisted)
        } finally {
            releaseFirst.countDown()
            queue.shutdown()
            executor.shutdownNow()
            store.close()
            lease.release()
            RestoreQuiescenceGate.release(owner)
        }
    }

    @Test
    fun failedDrainStillClosesOnceBeforeLeaseReleaseAndDoesNotPretendPersisted() {
        val lease = RestoreQuiescenceGate.beginWriter() ?: error("writer lease unavailable")
        val handle = RecordingHandle(insert = { false })
        val store = CirqaDatabaseEventLineStore({ handle })
        val log = testLog(store)
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor, capacity = 2)
        val order = Collections.synchronizedList(mutableListOf<String>())
        try {
            assertTrue(queue.submit { if (log.append("reading", mapOf("bpm" to 70))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED }.accepted)
            queue.shutdown {
                store.close()
                order += "close"
                lease.release()
                order += "release"
            }
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(0L, queue.snapshot().persisted)
            assertEquals(1L, queue.snapshot().failed)
            assertEquals(listOf("close", "release"), order)
            assertEquals(1, store.openCount)
            assertEquals(1, store.closeCount)
        } finally {
            queue.shutdown()
            executor.shutdownNow()
            store.close()
            lease.release()
        }
    }

    @Test
    fun stopWhileAppendRunsWaitsForAppendThenClosesAndRejectsLateWrites() {
        val insertStarted = CountDownLatch(1)
        val releaseInsert = CountDownLatch(1)
        val handle = RecordingHandle(insert = {
            insertStarted.countDown()
            check(releaseInsert.await(5, TimeUnit.SECONDS))
            true
        })
        val store = CirqaDatabaseEventLineStore({ handle })
        val log = testLog(store)
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor, capacity = 2)
        val closed = CountDownLatch(1)
        try {
            assertTrue(queue.submit { if (log.append("reading", mapOf("bpm" to 70))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED }.accepted)
            assertTrue(insertStarted.await(2, TimeUnit.SECONDS))
            queue.shutdown {
                store.close()
                closed.countDown()
            }
            assertFalse(closed.await(100, TimeUnit.MILLISECONDS))
            assertEquals(0, store.closeCount)
            releaseInsert.countDown()
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertEquals(1, store.closeCount)
            assertFalse(log.append("reading", mapOf("bpm" to 71)))
            assertEquals(1, store.openCount)
        } finally {
            releaseInsert.countDown()
            queue.shutdown()
            executor.shutdownNow()
            store.close()
        }
    }

    @Test
    fun repeatedRecorderLifecyclesUseFreshStoresAndIsolateFailures() {
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)
        repeat(3) { cycle ->
            val handle = RecordingHandle(insert = { line -> cycle != 1 || !line.contains("\"bpm\":71") })
            val store = CirqaDatabaseEventLineStore({
                opens.incrementAndGet()
                handle
            })
            val log = testLog(store)
            assertTrue(log.append("reading", mapOf("bpm" to 70)))
            val second = log.append("reading", mapOf("bpm" to 71))
            assertEquals(cycle != 1, second)
            store.close()
            store.close()
            closes.incrementAndGet()
        }
        assertEquals(3, opens.get())
        assertEquals(3, closes.get())
    }

    @Test
    fun leaseReleaseAndQuiescenceWaitForBlockingPhysicalClose() {
        val owner = Any()
        val lease = RestoreQuiescenceGate.beginWriter() ?: error("writer lease unavailable")
        assertTrue(RestoreQuiescenceGate.acquire(owner))
        val closeStarted = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val handle = RecordingHandle(insert = { true })
        var physicalCloseFinished = false
        val blockingHandle = object : CirqaLineHandle {
            override fun insertLine(line: String): Boolean = handle.insertLine(line)
            override fun close() {
                closeStarted.countDown()
                check(releaseClose.await(5, TimeUnit.SECONDS))
                handle.close()
                physicalCloseFinished = true
            }
        }
        val store = CirqaDatabaseEventLineStore({ blockingHandle })
        val log = testLog(store)
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor, capacity = 2)
        val order = Collections.synchronizedList(mutableListOf<String>())
        val released = CountDownLatch(1)
        try {
            assertTrue(queue.submit { if (log.append("reading", mapOf("bpm" to 70))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED }.accepted)
            val shutdownThread = Thread({
                queue.shutdown {
                    order += "in_close_callback"
                    store.close()
                    order += "physical_close_returned"
                    assertTrue("physical close must finish before lease release", physicalCloseFinished)
                    lease.release()
                    order += "lease_released"
                    released.countDown()
                }
            }, "r1-blocking-close-shutdown").also { it.start() }
            assertTrue(closeStarted.await(5, TimeUnit.SECONDS))
            assertEquals(0, store.closeCount)
            assertEquals(CirqaDatabaseEventLineStore.CloseState.CLOSING, store.closeState)
            assertFalse("restore must not pass while physical close is blocked",
                RestoreQuiescenceGate.awaitWritersIdle(30L))
            assertFalse(released.await(50, TimeUnit.MILLISECONDS))
            assertTrue("closing store must reject appends while closing", !store.appendLine("{}"))
            releaseClose.countDown()
            assertTrue("shutdown must complete after physical close", released.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("in_close_callback", "physical_close_returned", "lease_released"), order)
            assertEquals(1, store.closeCount)
            assertTrue(RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            shutdownThread.join(5_000)
        } finally {
            releaseClose.countDown()
            queue.shutdown()
            executor.shutdownNow()
            try { store.close() } catch (_: Exception) { }
            lease.release()
            RestoreQuiescenceGate.release(owner)
        }
    }

    @Test
    fun interruptedCloseWaiterDoesNotConfirmCloseAndPhysicalCloseCanStillFinish() {
        val closeStarted = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val handle = object : CirqaLineHandle {
            override fun insertLine(line: String): Boolean = true
            override fun close() {
                closeStarted.countDown()
                check(releaseClose.await(5, TimeUnit.SECONDS)) { "timed out waiting to release close" }
            }
        }
        val store = CirqaDatabaseEventLineStore({ handle })
        val log = testLog(store)
        assertTrue(log.append("reading", mapOf("bpm" to 70)))
        val executor = Executors.newSingleThreadExecutor()
        try {
            val physical = executor.submit<Throwable?> { runCatching { store.close() }.exceptionOrNull() }
            assertTrue(closeStarted.await(2, TimeUnit.SECONDS))
            val waiterError = AtomicReference<Throwable?>()
            val waiter = Thread({
                waiterError.set(runCatching { store.close() }.exceptionOrNull())
            }, "r1-interrupted-close-waiter").also { it.start() }
            val waitUntil = System.nanoTime() + 2_000_000_000L
            while (store.closeRequestedCount != 2 && System.nanoTime() < waitUntil) Thread.sleep(10)
            assertEquals("second close waiter must be registered", 2, store.closeRequestedCount)
            waiter.interrupt()
            waiter.join(2_000)
            val failure = waiterError.get()
            assertTrue("interrupted waiter must fail explicitly: $failure",
                failure is IllegalStateException && failure.cause is InterruptedException)
            assertEquals("interrupted waiter must not close or confirm the store",
                CirqaDatabaseEventLineStore.CloseState.CLOSING, store.closeState)
            assertEquals(0, store.closeCount)
            assertEquals(0, store.closeFailureCount)
            releaseClose.countDown()
            assertTrue(physical.get(5, TimeUnit.SECONDS) == null)
            assertEquals(CirqaDatabaseEventLineStore.CloseState.CLOSED, store.closeState)
            assertEquals(1, store.closeCount)
            assertEquals(2, store.closeRequestedCount)
        } finally {
            releaseClose.countDown()
            executor.shutdownNow()
            try { store.close() } catch (_: Exception) { }
        }
    }

    @Test
    fun failedPhysicalCloseDoesNotReleaseLeaseOrConfirmQuiescence() {
        val owner = Any()
        val lease = RestoreQuiescenceGate.beginWriter() ?: error("writer lease unavailable")
        assertTrue(RestoreQuiescenceGate.acquire(owner))
        val closeStarted = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val failure = IllegalStateException("synthetic physical close failure")
        val handle = object : CirqaLineHandle {
            override fun insertLine(line: String): Boolean = true
            override fun close() {
                closeStarted.countDown()
                check(releaseClose.await(5, TimeUnit.SECONDS))
                throw failure
            }
        }
        val store = CirqaDatabaseEventLineStore({ handle })
        val log = testLog(store)
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor, capacity = 2)
        val closeReturned = CountDownLatch(1)
        try {
            assertTrue(queue.submit { if (log.append("reading", mapOf("bpm" to 70))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED }.accepted)
            val shutdownThread = Thread({
                queue.shutdown {
                    try {
                        store.close()
                    } finally {
                        closeReturned.countDown()
                    }
                    lease.release() // must not be reached after a close failure
                }
            }, "r1-failed-close-shutdown").also { it.start() }
            assertTrue(closeStarted.await(5, TimeUnit.SECONDS))
            releaseClose.countDown()
            assertTrue(closeReturned.await(5, TimeUnit.SECONDS))
            assertTrue("drain callback failed and did not reach lease release",
                !RestoreQuiescenceGate.awaitWritersIdle(50L))
            assertEquals(0, store.closeCount)
            assertEquals(1, store.closeFailureCount)
            assertEquals(CirqaDatabaseEventLineStore.CloseState.FAILED, store.closeState)
            assertFalse("failed close must not report success", log.append("reading", mapOf("bpm" to 71)))
            shutdownThread.join(5_000)
        } finally {
            releaseClose.countDown()
            queue.shutdown()
            executor.shutdownNow()
            try { store.close() } catch (_: Exception) { }
            lease.release()
            RestoreQuiescenceGate.release(owner)
        }
    }
}

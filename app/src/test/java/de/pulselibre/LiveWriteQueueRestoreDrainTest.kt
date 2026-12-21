package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LiveWriteQueueRestoreDrainTest {
    @Test
    fun acceptedWritesDrainBeforeWriterLeaseAllowsRestoreToProceed() {
        val executor = Executors.newFixedThreadPool(2)
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 2)
        val writerLease = RestoreQuiescenceGate.beginWriter() ?: error("writer lease unavailable")
        val restoreToken = Any()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val writesFinished = CountDownLatch(2)
        var acquiredRestore = false
        try {
            assertTrue(queue.submit {
                firstStarted.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS)) { "timed out waiting to drain first write" }
                writesFinished.countDown()
                LiveWriteOutcome.PERSISTED
            }.accepted)
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
            assertTrue(queue.submit { writesFinished.countDown(); LiveWriteOutcome.PERSISTED }.accepted)

            assertTrue(RestoreQuiescenceGate.acquire(restoreToken))
            acquiredRestore = true
            assertFalse("restore must wait for the service-held writer lease",
                RestoreQuiescenceGate.awaitWritersIdle(30L))
            assertNull("exclusive restore must block new writer leases", RestoreQuiescenceGate.beginWriter())

            queue.shutdown()
            assertFalse(queue.submit { LiveWriteOutcome.PERSISTED }.accepted)
            releaseFirst.countDown()
            assertTrue(writesFinished.await(2, TimeUnit.SECONDS))
            assertTrue("queue failed to drain before writer lease release",
                executor.awaitTermination(2, TimeUnit.SECONDS))
            assertEquals(2L, queue.snapshot().persisted)
            assertEquals(0, queue.snapshot().inFlight)

            writerLease.release()
            assertTrue("restore did not observe drained writer lease",
                RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            assertNull(RestoreQuiescenceGate.beginWriter())
        } finally {
            releaseFirst.countDown()
            queue.shutdown()
            executor.awaitTermination(2, TimeUnit.SECONDS)
            writerLease.release()
            if (acquiredRestore) RestoreQuiescenceGate.release(restoreToken)
        }

        val resumedWriter = RestoreQuiescenceGate.beginWriter()
        assertTrue("writer should resume after restore releases exclusivity", resumedWriter != null)
        resumedWriter?.release()
    }
}

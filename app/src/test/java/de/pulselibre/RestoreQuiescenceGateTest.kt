package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RestoreQuiescenceGateTest {
    @Test fun exclusiveBarrierBlocksNewWritersAndWaitsForParallelWritersToDrain() {
        val start = CountDownLatch(2)
        val release = CountDownLatch(1)
        val done = CountDownLatch(2)
        val writers = List(2) {
            Thread {
                val lease = RestoreQuiescenceGate.beginWriter() ?: error("writer was unexpectedly blocked")
                start.countDown()
                try { release.await(5, TimeUnit.SECONDS) } finally { lease.release(); done.countDown() }
            }.also { it.start() }
        }
        val token = Any()
        try {
            assertTrue(start.await(2, TimeUnit.SECONDS))
            assertTrue(RestoreQuiescenceGate.acquire(token))
            assertNull(RestoreQuiescenceGate.beginWriter())
            assertFalse("exclusive operation passed while writers were active", RestoreQuiescenceGate.awaitWritersIdle(30L))
            release.countDown()
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertTrue(RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            assertNull(RestoreQuiescenceGate.beginWriter())
        } finally {
            release.countDown()
            writers.forEach { it.join(2_000L) }
            RestoreQuiescenceGate.release(token)
        }
        val afterRelease = RestoreQuiescenceGate.beginWriter()
        assertTrue("writer should resume after the database operation", afterRelease != null)
        afterRelease?.release()
    }

    @Test fun delayedServiceDrainKeepsExclusiveOperationWaiting() {
        val lease = RestoreQuiescenceGate.beginWriter() ?: error("writer lease unavailable")
        val token = Any()
        assertTrue(RestoreQuiescenceGate.acquire(token))
        try {
            val drained = CountDownLatch(1)
            Thread {
                Thread.sleep(100L) // model the GPS service flushing its last point and closing SQLite
                lease.release()
                drained.countDown()
            }.start()
            assertTrue(RestoreQuiescenceGate.awaitWritersIdle(2_000L))
            assertTrue(drained.await(1, TimeUnit.SECONDS))
        } finally {
            lease.release()
            RestoreQuiescenceGate.release(token)
        }
    }
}

package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BoundedLiveWriteQueueTest {
    @Test
    fun executesAcceptedTasksInFifoOrder() {
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 3)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(3)
        val seen = Collections.synchronizedList(mutableListOf<Int>())

        val first = queue.submit {
            started.countDown()
            release.await()
            seen += 1
            completed.countDown()
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        val second = queue.submit { seen += 2; completed.countDown() }
        val third = queue.submit { seen += 3; completed.countDown() }

        assertTrue(first.accepted)
        assertTrue(second.accepted)
        assertTrue(third.accepted)
        release.countDown()
        assertTrue(completed.await(2, TimeUnit.SECONDS))
        queue.shutdown()
        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
        assertEquals(listOf(1, 2, 3), seen)
    }

    @Test
    fun capacityIncludesActiveAndWaitingTasksAndRejectsWithoutBlocking() {
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 2)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondDone = CountDownLatch(1)

        val first = queue.submit {
            started.countDown()
            release.await()
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        val second = queue.submit { secondDone.countDown() }
        val before = System.nanoTime()
        val third = queue.submit { }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before)

        assertTrue(first.accepted)
        assertTrue(second.accepted)
        assertFalse(third.accepted)
        assertEquals(1, third.droppedCount)
        assertTrue("admission blocked caller for ${elapsedMs}ms", elapsedMs < 100)
        release.countDown()
        assertTrue(secondDone.await(2, TimeUnit.SECONDS))
        queue.shutdown()
        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
    }

    @Test
    fun shutdownStopsAdmissionAndDrainsAlreadyAcceptedTasksInOrder() {
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 3)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(2)
        val seen = Collections.synchronizedList(mutableListOf<Int>())

        assertTrue(queue.submit {
            started.countDown()
            release.await()
            seen += 1
            completed.countDown()
        }.accepted)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertTrue(queue.submit { seen += 2; completed.countDown() }.accepted)

        queue.shutdown()
        val afterShutdown = queue.submit { seen += 3 }
        assertFalse(afterShutdown.accepted)
        release.countDown()

        assertTrue(completed.await(2, TimeUnit.SECONDS))
        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
        assertEquals(listOf(1, 2), seen)
    }
}

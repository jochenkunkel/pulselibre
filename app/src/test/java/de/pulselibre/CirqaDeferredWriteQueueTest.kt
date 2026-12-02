package de.pulselibre

import de.pulselibre.ble.transport.CirqaDeferredWriteQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaDeferredWriteQueueTest {
    @Test fun queuedWritesWaitForCurrentCallbackAndRemainFifo() {
        val queue = CirqaDeferredWriteQueue<String>()
        queue.enqueue("ack-1")
        queue.enqueue("ack-2")

        assertEquals(2, queue.size)
        assertFalse(queue.isEmpty)
        assertNull(queue.removeNext(writePending = true))
        assertEquals(2, queue.size)
        assertEquals("ack-1", queue.removeNext(writePending = false))
        assertEquals("ack-2", queue.removeNext(writePending = false))
        assertNull(queue.removeNext(writePending = false))
        assertTrue(queue.isEmpty)
    }

    @Test fun clearDiscardsWritesWhenTheSessionIsTornDown() {
        val queue = CirqaDeferredWriteQueue<Int>()
        queue.enqueue(1)
        queue.enqueue(2)
        queue.clear()

        assertEquals(0, queue.size)
        assertTrue(queue.isEmpty)
        assertNull(queue.removeNext(writePending = false))
    }
}

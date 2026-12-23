package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CirqaDatabaseEventLineStoreTest {
    private fun testLog(store: CirqaEventLineStore): CirqaLocalLog = CirqaLocalLog(
        store,
        lineBuilder = { type, fields ->
            "{\"type\":\"$type\"," + fields.entries.joinToString(",") { "\"${it.key}\":${it.value}" } + "}"
        },
    )

    private class FakeHandle(
        private val result: (String) -> Boolean = { true },
        private val onInsert: ((String) -> Unit)? = null,
        private val onClose: (() -> Unit)? = null,
    ) : CirqaLineHandle {
        val lines = ArrayList<String>()
        var closes = 0
        override fun insertLine(line: String): Boolean {
            onInsert?.invoke(line)
            val ok = result(line)
            if (ok) lines += line
            return ok
        }
        override fun close() {
            closes++
            onClose?.invoke()
        }
    }

    @Test
    fun opensLazilyOnceAndReusesHandleAcrossAppendsUntilSingleClose() {
        val opens = AtomicInteger(0)
        val handle = FakeHandle()
        val store = CirqaDatabaseEventLineStore({
            opens.incrementAndGet()
            handle
        })
        val log = testLog(store)

        assertEquals(0, store.openCount)
        assertTrue(log.append("session_start", mapOf("mode" to "test")))
        assertTrue(log.append("reading", mapOf("bpm" to 70)))
        assertTrue(log.append("reading", mapOf("bpm" to 71)))
        assertEquals(1, opens.get())
        assertEquals(1, store.openCount)
        assertEquals(3, handle.lines.size)
        assertEquals(0, handle.closes)

        store.close()
        store.close()
        assertEquals(1, handle.closes)
        assertEquals(1, store.closeCount)
        assertEquals(1, opens.get())
        assertFalse(store.isOpen) // handle no longer held
    }

    @Test
    fun appendAfterCloseReturnsFalseWithoutReopeningAndLogReportsStoreFalse() {
        val opens = AtomicInteger(0)
        val handle = FakeHandle()
        val store = CirqaDatabaseEventLineStore({
            opens.incrementAndGet()
            handle
        })
        val log = testLog(store)
        assertTrue(log.append("reading", mapOf("bpm" to 70)))
        store.close()
        assertFalse(log.append("reading", mapOf("bpm" to 71)))
        assertEquals("store_returned_false", log.lastFailureCode)
        assertEquals(1, opens.get())
        assertEquals(1, store.closeCount)
    }

    @Test
    fun closeWithoutAnyAppendDoesNotOpenAndIsIdempotent() {
        val opens = AtomicInteger(0)
        val store = CirqaDatabaseEventLineStore({
            opens.incrementAndGet()
            FakeHandle()
        })
        store.close()
        store.close()
        assertEquals(0, opens.get())
        assertEquals(0, store.openCount)
        assertEquals(0, store.closeCount)
    }

    @Test
    fun failedOpenDoesNotLeakHandleAndNextAppendRetries() {
        val attempts = AtomicInteger(0)
        val handle = FakeHandle()
        val store = CirqaDatabaseEventLineStore({
            if (attempts.incrementAndGet() == 1) throw IllegalStateException("synthetic open failure")
            handle
        })
        val log = testLog(store)
        assertFalse(log.append("reading", mapOf("bpm" to 70)))
        assertEquals("append_exception_IllegalStateException", log.lastFailureCode)
        assertEquals(0, store.openCount)
        assertTrue(log.append("reading", mapOf("bpm" to 71)))
        assertEquals(2, attempts.get())
        assertEquals(1, store.openCount)
        assertEquals(1, handle.lines.size)
        store.close()
        assertEquals(1, handle.closes)
    }

    @Test
    fun failedWriteKeepsSameOpenHandleForExistingRetryPath() {
        val opens = AtomicInteger(0)
        val handle = FakeHandle(result = { line -> !line.contains("\"bpm\":70") })
        val store = CirqaDatabaseEventLineStore({
            opens.incrementAndGet()
            handle
        })
        val log = testLog(store)
        assertFalse(log.append("reading", mapOf("bpm" to 70)))
        assertEquals("store_returned_false", log.lastFailureCode)
        assertTrue(log.append("reading", mapOf("bpm" to 71)))
        assertEquals(1, opens.get())
        assertEquals(1, store.openCount)
        assertEquals(1, handle.lines.size)
        store.close()
        assertEquals(1, handle.closes)
    }

    @Test
    fun concurrentAppendAndCloseSerializeWithoutReopening() {
        val opens = AtomicInteger(0)
        val insertStarted = CountDownLatch(1)
        val releaseInsert = CountDownLatch(1)
        val handleCloses = AtomicInteger(0)
        val handle = FakeHandle(onInsert = { line ->
            if (line.contains("blocking")) {
                insertStarted.countDown()
                check(releaseInsert.await(5, TimeUnit.SECONDS)) { "timed out waiting to release append" }
                // If close raced before this append, the handle would already be closing/closed.
                assertEquals(0, handleCloses.get())
            }
        }, onClose = { handleCloses.incrementAndGet() })
        val store = CirqaDatabaseEventLineStore({
            opens.incrementAndGet()
            handle
        })
        val log = testLog(store)
        val writer = Executors.newFixedThreadPool(2)
        try {
            val append = writer.submit<Boolean> { log.append("reading", mapOf("marker" to "blocking")) }
            assertTrue(insertStarted.await(2, TimeUnit.SECONDS))
            val close = writer.submit { store.close() }
            Thread.sleep(100)
            assertEquals("close must wait for the running append", 0, handleCloses.get())
            releaseInsert.countDown()
            assertTrue(append.get(5, TimeUnit.SECONDS))
            close.get(5, TimeUnit.SECONDS)
            assertEquals(1, handleCloses.get())
            assertFalse(log.append("reading", mapOf("bpm" to 72)))
            assertEquals(1, opens.get())
        } finally {
            releaseInsert.countDown()
            writer.shutdownNow()
            store.close()
        }
    }

    @Test
    fun independentStoresDoNotShareHandlesOrCloseEachOther() {
        val first = FakeHandle()
        val second = FakeHandle()
        val firstOpens = AtomicInteger(0)
        val secondOpens = AtomicInteger(0)
        val storeA = CirqaDatabaseEventLineStore({ firstOpens.incrementAndGet(); first })
        val storeB = CirqaDatabaseEventLineStore({ secondOpens.incrementAndGet(); second })
        val logA = testLog(storeA)
        val logB = testLog(storeB)
        assertTrue(logA.append("reading", mapOf("bpm" to 70)))
        assertTrue(logB.append("reading", mapOf("bpm" to 71)))
        storeA.close()
        assertEquals(1, first.closes)
        assertEquals(0, second.closes)
        assertTrue(logB.append("reading", mapOf("bpm" to 72)))
        assertFalse(logA.append("reading", mapOf("bpm" to 73)))
        storeB.close()
        assertEquals(1, second.closes)
        assertEquals(1, firstOpens.get())
        assertEquals(1, secondOpens.get())
    }

    @Test
    fun closeFailureStillMarksStoreClosedAndNeverRetriesOrReopens() {
        val handle = FakeHandle(onClose = { throw IllegalStateException("synthetic close failure") })
        val opens = AtomicInteger(0)
        val store = CirqaDatabaseEventLineStore({
            opens.incrementAndGet()
            handle
        })
        val log = testLog(store)
        assertTrue(log.append("reading", mapOf("bpm" to 70)))
        try {
            store.close()
            fail("close error must not be hidden")
        } catch (_: IllegalStateException) {
            // expected
        }
        store.close()
        assertEquals(1, handle.closes)
        assertEquals(1, store.closeCount)
        assertFalse(log.append("reading", mapOf("bpm" to 71)))
        assertEquals(1, opens.get())
    }
}

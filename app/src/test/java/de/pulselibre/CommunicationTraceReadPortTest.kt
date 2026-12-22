package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommunicationTraceReadPortTest {
    private val request = CommunicationTraceReadRequest(fromMs = 100L, toMs = 200L, withPayloads = true)

    @Test fun helperReturnsPortTraceAndPassesRequest() {
        val expected = CommunicationTrace.Trace(total = 1L, totalBytes = 2L, entries = emptyList())
        val actual = readCommunicationTraceOrNull(CommunicationTraceReadPort { requested ->
            assertEquals(request, requested)
            expected
        }, request)
        assertEquals(expected, actual)
    }

    @Test fun helperReturnsNullWhenPortFails() {
        val actual = readCommunicationTraceOrNull(CommunicationTraceReadPort { error("archive unavailable") }, request)
        assertNull(actual)
    }
}

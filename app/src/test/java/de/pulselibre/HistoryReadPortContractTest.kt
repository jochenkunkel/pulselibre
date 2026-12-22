package de.pulselibre

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class HistoryReadPortContractTest {
    @Test fun delegatesWindowAndSectionsAndReturnsPortSnapshot() {
        val now = Instant.parse("2026-12-22T12:00:00Z")
        val expected = HistorySnapshot(
            range = HistoryRange.WEEK,
            start = now.minus(HistoryRange.WEEK.duration),
            end = now,
            heartRate = emptyList(),
            oxygen = emptyList()
        )
        var captured: HistoryReadRequest? = null
        val port = HistoryReadPort { request, cancellation ->
            assertEquals(null, cancellation)
            captured = request
            expected
        }

        val snapshot = CirqaHistoryReader(port).read(
            HistoryRange.WEEK, now, offset = 1, sections = setOf("heart_rate")
        )

        val request = requireNotNull(captured)
        assertEquals(HistoryRange.WEEK, request.range)
        assertEquals(now, request.now)
        assertEquals(1, request.offset)
        assertEquals(setOf("heart_rate"), request.sections)
        assertSame(expected, snapshot)
    }
}

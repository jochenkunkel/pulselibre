package de.pulselibre

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FitHistoryReadPortContractTest {
    @Test fun mapsBoundedRowsAndDelegatesLatestRequests() {
        val start = Instant.ofEpochMilli(1_000L)
        val end = Instant.ofEpochMilli(4_000L)
        val newest = Instant.ofEpochMilli(9_000L)
        val kinds = mapOf(BandRecordKind.MONITORING to 2)
        val rows = listOf(
            ProjectionPoint(1_000L, 70.4, "bpm"),
            ProjectionPoint(1_200L, 71.5, "bpm"),
            ProjectionPoint(1_300L, 0.0, "bpm"),
            ProjectionPoint(1_400L, 300.0, "bpm"),
            ProjectionPoint(1_500L, 75.0, "other"),
            ProjectionPoint(2_000L, 72.0, "bpm")
        )
        val snapshot = FitHistoryWindowSnapshot(rows, available = true, truncated = false, newest = newest, kinds = kinds, duplicates = 1)
        var readRequest: FitHistorySeriesReadRequest? = null
        var latestRequest: FitHistoryLatestRequest? = null
        val latest = Instant.ofEpochMilli(5_000L)
        val port = object : FitHistoryReadPort {
            override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot {
                readRequest = request
                return snapshot
            }
            override fun latest(request: FitHistoryLatestRequest): Instant? {
                latestRequest = request
                return latest
            }
        }
        val reader = FitHistoryReader(port)

        val window = reader.read(BandSeries.HEART_RATE, start, end)

        val request = requireNotNull(readRequest)
        assertEquals(BandSeries.HEART_RATE, request.series)
        assertEquals(start, request.start)
        assertEquals(end, request.end)
        assertEquals(listOf(70 to 1_000L, 72 to 1_200L, 72 to 2_000L), window.points.map { it.value to it.receivedAt.toEpochMilli() })
        assertTrue(window.available)
        assertFalse(window.truncated)
        assertEquals(newest, window.newest)
        assertEquals(kinds, window.kinds)
        assertEquals(1, window.duplicates)

        val latestAt = reader.latestMeasuredAt(BandSeries.SPO2, Instant.ofEpochMilli(8_000L))
        assertSame(latest, latestAt)
        val latestQuery = requireNotNull(latestRequest)
        assertEquals("spo2", latestQuery.metric)
        assertEquals(Instant.ofEpochMilli(8_000L), latestQuery.notAfter)

        latestRequest = null
        assertSame(latest, reader.newestMeasuredAt())
        assertEquals(Instant.ofEpochMilli(Long.MAX_VALUE / 4), latestRequest!!.notAfter)
    }
}

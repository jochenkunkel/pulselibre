package de.pulselibre

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoricalObservationPagingTest {
    private fun obs(id: String, time: Long, metric: String = "heart_rate") = HistoricalObservation(
        deviceId = "device-a",
        metric = metric,
        measuredAt = Instant.ofEpochMilli(time),
        value = 70.0,
        unit = "bpm",
        sampleId = id,
        receivedAt = null,
        provenance = null
    )

    @Test fun pageAssemblesLimitCursorFromLastReturnedRowWithoutMutatingRows() {
        val rows = listOf(obs("a", 1_000L), obs("b", 2_000L, "spo2"), obs("c", 3_000L))
        val full = historicalObservationPage(rows, 2)
        assertEquals(listOf("a", "b"), full.observations.map { it.sampleId })
        assertEquals(
            HistoricalObservationQuery.Cursor(2_000L, "device-a", "spo2", "b"),
            full.next
        )
        assertNull(historicalObservationPage(rows.take(2), 2).next)
        assertEquals(rows.take(2), historicalObservationPage(rows, 2).observations)
    }

    @Test fun emptyPageHasNoCursor() {
        val page = historicalObservationPage(emptyList(), 10)
        assertEquals(emptyList<HistoricalObservation>(), page.observations)
        assertNull(page.next)
    }

    @Test fun projectionMergeAddsCountsSumsExtremaAndDropsEmptyBuckets() {
        val raw = listOf(
            HistoricalObservationProjectionBucket(0, 2, 140.0, 60.0, 80.0),
            HistoricalObservationProjectionBucket(1, 0, 999.0, 0.0, 0.0)
        )
        val compacted = listOf(
            HistoricalObservationProjectionBucket(0, 3, 210.0, 65.0, 75.0),
            HistoricalObservationProjectionBucket(2, 1, 80.0, 80.0, 80.0)
        )
        val merged = mergeProjectionBuckets(raw, compacted)
        assertEquals(listOf(
            HistoricalObservationProjectionBucket(0, 5, 350.0, 60.0, 80.0),
            HistoricalObservationProjectionBucket(2, 1, 80.0, 80.0, 80.0)
        ), merged)
    }
}

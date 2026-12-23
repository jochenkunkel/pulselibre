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

    @Test fun sameTimestampCursorContainsAllLexicographicKeyPartsAndStopsAtLimit() {
        fun row(device: String, metric: String, sample: String) = HistoricalObservation(
            deviceId = device, metric = metric, measuredAt = Instant.ofEpochMilli(2_000),
            value = 70.0, unit = "bpm", sampleId = sample, receivedAt = Instant.ofEpochMilli(2_500), provenance = null
        )
        val ordered = listOf(
            row("dev-a", "heart_rate", "a1"),
            row("dev-a", "heart_rate", "a2"),
            row("dev-a", "speed", "s1"),
            row("dev-b", "heart_rate", "b1"),
        )
        val first = historicalObservationPage(ordered, 2)
        assertEquals(listOf("a1", "a2"), first.observations.map { it.sampleId })
        assertEquals(HistoricalObservationQuery.Cursor(2_000L, "dev-a", "heart_rate", "a2"), first.next)
        val second = historicalObservationPage(ordered.drop(2), 2)
        assertEquals(listOf("s1", "b1"), second.observations.map { it.sampleId })
        assertNull("exact limit+1 handling stops at last available row", second.next)
        val truncated = historicalObservationPage(ordered, 3)
        assertEquals(listOf("a1", "a2", "s1"), truncated.observations.map { it.sampleId })
        assertEquals("cursor advances on metric before sample id", "dev-a", truncated.next?.deviceId)
        assertEquals("speed", truncated.next?.metric)
        assertEquals(2_500L, truncated.observations.first().receivedAt!!.toEpochMilli())
    }

    @Test fun limitOneAdvancesACursorForEveryRemainingRow() {
        fun row(device: String, at: Long) = HistoricalObservation(
            deviceId = device, metric = "heart_rate", measuredAt = Instant.ofEpochMilli(at),
            value = 70.0, unit = "bpm", sampleId = "$device-$at", receivedAt = null, provenance = null
        )
        var remaining = listOf(row("a", 1_000), row("a", 2_000), row("b", 2_000))
        val seen = ArrayList<String>()
        var cursor: HistoricalObservationQuery.Cursor? = null
        while (remaining.isNotEmpty()) {
            val page = historicalObservationPage(remaining, 1)
            seen += page.observations.single().sampleId
            cursor = page.next
            if (page.next == null) {
                assertNull("single remaining row has no cursor", cursor)
                break
            }
            remaining = remaining.drop(1)
        }
        assertEquals(listOf("a-1000", "a-2000", "b-2000"), seen)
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

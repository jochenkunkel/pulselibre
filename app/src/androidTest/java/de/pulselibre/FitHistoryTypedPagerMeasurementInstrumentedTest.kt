package de.pulselibre

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Synthetic ART/JVM-object measurement for the strict typed FIT pager at 5k/25k/100k/150k rows. No SQLite/storage,
 * UI, hardware or energy claim; memory is an approximate retained-heap delta after System.gc().
 */
@RunWith(AndroidJUnit4::class)
class FitHistoryTypedPagerMeasurementInstrumentedTest {
    private val sha = "a".repeat(64)
    private val start = Instant.parse("2026-12-01T00:00:00Z")
    private val end = Instant.parse("2026-12-23T00:00:00Z")

    private fun generatePage(query: HistoricalObservationQuery, total: Int, baseMs: Long): HistoricalObservationPage {
        val from = query.after?.sampleId?.removePrefix("s-")?.toIntOrNull()?.plus(1) ?: 0
        val to = minOf(total, from + query.limit)
        val rows = (from until to).map { index ->
            HistoricalObservation(
                deviceId = "synthetic-fit-measure",
                metric = "heart_rate",
                measuredAt = Instant.ofEpochMilli(baseMs + index * 100L),
                value = 70.0 + (index % 20),
                unit = "bpm",
                sampleId = "s-$index",
                receivedAt = null,
                provenance = HistoricalObservation.Provenance(
                    sourceFileSha256 = sha,
                    recordOrdinal = index,
                    globalMessageNumber = 20,
                    fieldNumber = 3,
                    quality = "PROFILE_VALID",
                    decoderVersion = "decoder-1",
                    timestampOrigin = "DIRECT",
                ),
            )
        }
        val next = if (to < total) {
            val last = rows.last()
            HistoricalObservationQuery.Cursor(last.measuredAt.toEpochMilli(), last.deviceId, last.metric, last.sampleId)
        } else null
        return HistoricalObservationPage(rows, next)
    }

    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    @Test fun measuresRequiredSyntheticTypedPagerSizes() {
        val baseMs = start.toEpochMilli()
        for (count in listOf(5_000, 25_000, 100_000, 150_000)) {
            val timings = ArrayList<Long>()
            repeat(3) {
                val started = System.nanoTime()
                val result = FitHistoryTypedPager.read(
                    metric = "heart_rate", start = start, end = end,
                    maxPoints = count, pageLimit = 5_000,
                ) { query -> generatePage(query, count, baseMs) }
                timings += System.nanoTime() - started
                assertEquals(count, result.observations.size)
                assertFalse(result.truncated)
            }
            System.gc()
            Thread.sleep(20)
            val before = usedHeap()
            val result = FitHistoryTypedPager.read(
                metric = "heart_rate", start = start, end = end,
                maxPoints = count, pageLimit = 5_000,
            ) { query -> generatePage(query, count, baseMs) }
            val retained = maxOf(0L, usedHeap() - before)
            assertEquals(count, result.observations.size)
            assertFalse(result.truncated)
            val sorted = timings.sorted()
            println(
                "FIT_HISTORY_TYPED_PAGER count=$count runs=${timings.size} " +
                    "medianMs=${String.format(Locale.ROOT, "%.2f", sorted[sorted.size / 2] / 1_000_000.0)} " +
                    "maxMs=${String.format(Locale.ROOT, "%.2f", sorted.last() / 1_000_000.0)} " +
                    "retainedApproxBytes=$retained retainedApproxKiB=${retained / 1024} " +
                    "scope=synthetic_historical_objects_no_sqlite_no_hardware"
            )
            assertTrue("measured retained heap estimate must be non-negative", retained >= 0L)
            // Drop result before next size and encourage collection.
            @Suppress("UNUSED_VARIABLE")
            val release = result.observations.size
            System.gc()
        }
    }

    @Test fun overMaxPointsIsExplicitlyTruncatedWithoutSilentDropping() {
        val baseMs = start.toEpochMilli()
        val result = FitHistoryTypedPager.read(
            metric = "heart_rate", start = start, end = end,
            maxPoints = 150_000, pageLimit = 5_000,
        ) { query -> generatePage(query, 150_001, baseMs) }
        assertEquals(150_000, result.observations.size)
        assertTrue("150001 rows must report truncated=true", result.truncated)
        assertEquals("s-0", result.observations.first().sampleId)
        assertEquals("s-149999", result.observations.last().sampleId)
    }
}

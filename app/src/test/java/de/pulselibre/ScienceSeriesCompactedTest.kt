package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScienceSeriesCompactedTest {
    private fun rollup(metric: String, unit: String, start: Long, end: Long, count: Long, sum: Double, min: Double, max: Double) =
        ObservationRollups.Rollup("band", metric, unit, 1, start, end, count, sum, min, max, start, end - 1, max)

    @Test fun compactedPeriodFillsTheAnalysisInsteadOfAGap() {
        val buckets = sortedMapOf<Long, ScienceSeriesLoader.Acc>()
        ScienceSeriesLoader.addCompacted(buckets, listOf(rollup("heart_rate", "bpm", 0, 3_600_000, 3600, 3600 * 70.0, 50.0, 140.0)),
            ScienceSeriesLoader.HEART_RATE_BAND, 0, 86_400_000, 86_400)
        val only = buckets.values.single()
        assertEquals(3600L, only.count)
        assertEquals(70.0, only.sum / only.count, 1e-9)
        assertEquals(50.0, only.min, 0.0)
        assertEquals(140.0, only.max, 0.0)
        assertEquals(1_800_000L / 86_400, buckets.keys.single())
    }

    @Test fun compactedValuesAreWeightedWithRawValuesOfTheSameBucket() {
        val buckets = sortedMapOf(0L to ScienceSeriesLoader.Acc().apply { add(1, 100.0, 100.0, 100.0) })
        ScienceSeriesLoader.addCompacted(buckets, listOf(rollup("heart_rate", "bpm", 0, 600_000, 299, 299 * 60.0, 55.0, 65.0)),
            ScienceSeriesLoader.HEART_RATE_BAND, 0, 86_400_000, 3_600_000)
        val a = buckets.getValue(0L)
        assertEquals(300L, a.count)
        assertEquals((299 * 60.0 + 100) / 300, a.sum / a.count, 1e-9)
        assertEquals(55.0, a.min, 0.0)
        assertEquals(100.0, a.max, 0.0)
    }

    @Test fun otherMetricsUnitsEmptyAndOutOfRangeRowsAreIgnored() {
        val buckets = sortedMapOf<Long, ScienceSeriesLoader.Acc>()
        ScienceSeriesLoader.addCompacted(buckets, listOf(
            rollup("spo2", "percent", 0, 600_000, 10, 950.0, 90.0, 99.0),
            rollup("heart_rate", "count", 0, 600_000, 10, 700.0, 60.0, 80.0),
            rollup("heart_rate", "bpm", 0, 600_000, 0, 0.0, 0.0, 0.0),
            rollup("heart_rate", "bpm", 90_000_000, 90_600_000, 10, 700.0, 60.0, 80.0),
            rollup("heart_rate", "bpm", 0, 600_000, 10, Double.NaN, 60.0, 80.0)
        ), ScienceSeriesLoader.HEART_RATE_BAND, 0, 86_400_000, 3_600_000)
        assertTrue(buckets.isEmpty())
    }
}

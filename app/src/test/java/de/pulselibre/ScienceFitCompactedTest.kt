package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** #998 on the FIT all-day card: compacted buckets appear, buckets holding activity values never do. */
class ScienceFitCompactedTest {
    private val hr = ScienceFitSeriesAdapter.Metric.HEART_RATE
    private fun rollup(start: Long, end: Long, n: Long = 10, sum: Double = 700.0, min: Double = 60.0, max: Double = 80.0,
                       metric: String = "heart_rate", unit: String = "bpm") =
        ObservationRollups.Rollup("cirqa-fit", metric, unit, 1, start, end, n, sum, min, max, start, end - 1, 70.0)
    private fun series(vararg t: Long) = SeriesData("heart_rate", "bpm", SeriesOrigin.BAND, SeriesTimeBasis.BAND_CLOCK,
        0, 100_000, null, t.map { SeriesPoint(it, 65.0) })

    @Test fun compactedBucketWithoutActivityIsAddedWithItsStatistics() {
        val out = ScienceFitSeriesAdapter.withCompacted(series(90_000), hr, listOf(rollup(10_000, 20_000)), emptyList())
        assertEquals(listOf(15_000L, 90_000L), out.points.map { it.timeMs })
        val p = out.points.first()
        assertEquals(70.0, p.value!!, 1e-9); assertEquals(10, p.count); assertEquals(60.0, p.low!!, 0.0); assertEquals(80.0, p.high!!, 0.0)
    }

    @Test fun bucketsWithActivityValuesOtherMetricsInvalidRangesAndOutsideAreLeftOut() {
        val rollups = listOf(
            rollup(10_000, 20_000),                       // contains an activity value at 19_999
            rollup(20_000, 30_000),                       // activity value exactly at its end: not inside
            rollup(30_000, 40_000, metric = "stress"),
            rollup(40_000, 50_000, min = 0.0),            // heart rate 0 is a status value, not a measurement
            rollup(40_000, 50_000, n = 0),
            rollup(200_000, 210_000))                     // outside the range
        val out = ScienceFitSeriesAdapter.withCompacted(series(), hr, rollups, listOf(30_000L, 19_999L))
        assertEquals(listOf(25_000L), out.points.map { it.timeMs })
    }

    @Test fun nothingToAddKeepsTheSeries() {
        val s = series(1_000)
        assertSame(s, ScienceFitSeriesAdapter.withCompacted(s, hr, emptyList(), emptyList()))
    }
}

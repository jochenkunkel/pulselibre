package de.pulselibre

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure regression matrix for the second #1418 follow-up (B6/B7/N1/N5). Synthetic data only. */
class Dashboard1418Followup2UnitTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026, 12, 25)

    @Test
    fun crossSourceMergePreservesDistinctEqualValueMeasurementsAndIsOrderIndependent() {
        val t = day.atTime(10, 0).atZone(berlin).toInstant()
        val live = listOf(t to 70.0, t.plusSeconds(600) to 80.0)
        val fit = listOf(t.plusSeconds(180) to 70.0)
        val forward = DashboardPeriodReader.mergeLiveAndFit(DashboardMeasurement.PULSE, berlin, live, fit)
        val reversed = DashboardPeriodReader.mergeLiveAndFit(DashboardMeasurement.PULSE, berlin, live, fit.reversed())
        assertEquals("import/log order must not change the result", forward, reversed)
        // N8: no shared live/FIT identity exists, so equal values at different times remain three measurements.
        assertEquals(3, forward.size)
        assertEquals((70.0 + 70.0 + 80.0) / 3.0, forward.map { it.second }.average(), 1e-9)

        // A corrected FIT value is also a distinct measurement; both remain.
        val changed = DashboardPeriodReader.mergeLiveAndFit(
            DashboardMeasurement.PULSE, berlin, live, listOf(t.plusSeconds(180) to 71.0),
        )
        assertEquals(listOf(70.0, 71.0, 80.0), changed.map { it.second }.sorted())

        // Multiple same-value candidates in either direction are all kept, symmetrically.
        val liveOneFitTwo = DashboardPeriodReader.mergeLiveAndFit(
            DashboardMeasurement.PULSE, berlin, listOf(t to 60.0),
            listOf(t.plusSeconds(120) to 60.0, t.plusSeconds(240) to 60.0),
        )
        val liveTwoFitOne = DashboardPeriodReader.mergeLiveAndFit(
            DashboardMeasurement.PULSE, berlin, listOf(t to 60.0, t.plusSeconds(240) to 60.0),
            listOf(t.plusSeconds(120) to 60.0),
        )
        assertEquals(3, liveOneFitTwo.size)
        assertEquals(3, liveTwoFitOne.size)

        // Without shared record identity, even exact instant+value live/FIT entries are both kept (B6/N14).
        assertEquals(2, DashboardPeriodReader.mergeLiveAndFit(
            DashboardMeasurement.PULSE, berlin, listOf(t to 60.0), listOf(t to 60.0),
        ).size)

        // Calendar-day boundary: identical values 4 minutes apart across local midnight are two readings.
        val next = day.plusDays(1)
        val midnight = DashboardPeriodReader.mergeLiveAndFit(
            DashboardMeasurement.PULSE, berlin,
            listOf(day.atTime(23, 58).atZone(berlin).toInstant() to 60.0),
            listOf(
                next.atTime(0, 2).atZone(berlin).toInstant() to 60.0,
                next.atTime(12, 0).atZone(berlin).toInstant() to 70.0,
            ),
        )
        val daily = DashboardDailyValues.summarize(midnight, DashboardMeasurement.PULSE, berlin, day, next.plusDays(1))
        assertEquals(65.0, daily[next]!!, 0.0)
    }

    @Test
    fun restingPulseKeepsBothGenuineEqualValuesForItsMedian() {
        val t0 = day.atTime(10, 0).atZone(berlin).toInstant()
        val live = listOf(t0 to 60.0, day.atTime(12, 0).atZone(berlin).toInstant() to 70.0)
        val fit = listOf(t0.plusSeconds(120) to 60.0)
        val merged = DashboardPeriodReader.mergeLiveAndFit(DashboardMeasurement.RESTING_PULSE, berlin, live, fit)
        assertEquals(3, merged.size)
        val median = DashboardDailyValues.summarize(merged, DashboardMeasurement.RESTING_PULSE, berlin, day, day.plusDays(1))[day]!!
        assertEquals(60.0, median, 0.0)
    }

    @Test
    fun dailySummaryCountsSingleMeasurementDaysSeparatelyFromValidDays() {
        val d1 = day.minusDays(1)
        val d2 = day.minusDays(2)
        val d3 = day.minusDays(3)
        val t1 = d1.atTime(9, 0).atZone(berlin).toInstant()
        val t2 = d2.atTime(9, 0).atZone(berlin).toInstant()
        val t3 = d3.atTime(9, 0).atZone(berlin).toInstant()
        val points = listOf(
            t1 to 60.0, // one accepted measurement
            t2 to 60.0, t2.plusSeconds(60) to 70.0, t2.plusSeconds(120) to 80.0,
            // conflicting values at the same instant reject that day instead of inventing a value
            t3 to 50.0, t3 to 55.0,
        )
        val summary = DashboardDailyValues.summarizeDetailed(points, DashboardMeasurement.PULSE, berlin, day.minusDays(7), day)
        assertEquals(mapOf(d1 to 60.0, d2 to 70.0), summary.values)
        assertEquals(1, summary.sampleCounts[d1])
        assertEquals(3, summary.sampleCounts[d2])
        assertNull(summary.sampleCounts[d3])
        val stats = DashboardStatisticsCalculator.period(summary.values, day, 7, summary.sampleCounts)
        assertEquals(2, stats.validDays)
        assertEquals(1, stats.singleSampleDays)
        assertEquals(2.0 / 7.0, stats.coverageFraction!!, 1e-9)
    }

    @Test
    fun rollupDayAggregationNeverInventsMedianOrSumsOrigins() {
        fun row(fit: Boolean, count: Long, sum: Double, min: Double, max: Double) = DashboardRollupDay(
            "dev", "metric", "unit", 0, 100, count, sum, min, max, 10, max, fit,
        )
        // Gauge mean is exact from sum/count.
        assertEquals(70.0, DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.PULSE, listOf(row(true, 3, 210.0, 60.0, 80.0)),
        )!!, 0.0)
        // Cumulative counters use the day maximum, never the sum.
        assertEquals(8000.0, DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.STEPS, listOf(row(false, 3, 8700.0, 200.0, 8000.0)),
        )!!, 0.0)
        // Resting pulse: diverse values -> median unknown, not replaced by the arithmetic mean.
        assertNull(DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.RESTING_PULSE, listOf(row(true, 3, 180.0, 50.0, 70.0)),
        ))
        // Exact cases only: single value, two values, constant series, weighted constant rows.
        assertEquals(60.0, DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.RESTING_PULSE, listOf(row(true, 1, 60.0, 60.0, 60.0)),
        )!!, 0.0)
        assertEquals(65.0, DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.RESTING_PULSE, listOf(row(true, 2, 130.0, 60.0, 70.0)),
        )!!, 0.0)
        assertEquals(60.0, DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.RESTING_PULSE, listOf(row(true, 5, 300.0, 60.0, 60.0)),
        )!!, 0.0)
        assertEquals(70.0, DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.RESTING_PULSE,
            listOf(row(true, 2, 120.0, 60.0, 60.0), row(true, 3, 210.0, 70.0, 70.0)),
        )!!, 0.0)
        // N9: rollups of different origins are combined explicitly instead of dropping one source.
        assertEquals(72.5, DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.PULSE,
            listOf(row(true, 1, 75.0, 75.0, 75.0), row(false, 1, 70.0, 70.0, 70.0)),
        )!!, 0.0)
        assertEquals(8000.0, DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.STEPS,
            listOf(row(true, 1, 500.0, 500.0, 500.0), row(false, 2, 8800.0, 800.0, 8000.0)),
        )!!, 0.0)
        // A two-sample rollup row proves its two values (min/max); combined with a raw value the median is exact.
        assertEquals(60.0, DashboardPeriodReader.aggregateRollupDay(
            DashboardMeasurement.RESTING_PULSE,
            listOf(row(true, 2, 130.0, 60.0, 70.0), row(false, 1, 50.0, 50.0, 50.0)),
        )!!, 0.0)
    }

    @Test
    fun canonicalDeviceModeHidesFitOnlyOptions() {
        assertTrue(DashboardTileFeature.BAND_HISTORY in DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.HEART))
        assertTrue(DashboardTileFeature.BAND_DAY_TOTAL in DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.idFor(DashboardMeasurement.CALORIES_ACTIVE)))
        assertTrue(DashboardTileFeature.BAND_HISTORY in CANONICAL_DEVICE_UNSUPPORTED_FEATURES)
        assertTrue(DashboardTileFeature.BAND_DAY_TOTAL in CANONICAL_DEVICE_UNSUPPORTED_FEATURES)
        val filtered = DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.HEART) - CANONICAL_DEVICE_UNSUPPORTED_FEATURES
        assertTrue(DashboardTileFeature.BAND_HISTORY !in filtered)
        assertTrue(DashboardTileFeature.TODAY_AVG in filtered)
    }
}

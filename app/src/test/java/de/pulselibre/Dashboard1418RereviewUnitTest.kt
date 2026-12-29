package de.pulselibre

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Independent re-review probes for #1418 (2026-12-29). Pure synthetic data; no product changes. */
class Dashboard1418RereviewUnitTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026, 12, 25)

    @Test
    fun canonicalRulesAreSharedForRestingPulseStepsAndGauges() {
        val t1 = day.atTime(6, 0).atZone(berlin).toInstant()
        val t2 = day.atTime(7, 0).atZone(berlin).toInstant()
        val t3 = day.atTime(8, 0).atZone(berlin).toInstant()
        val rhr = listOf(t1 to 50.0, t2 to 60.0, t3 to 100.0)
        assertEquals(60.0, DailyAggregation.group(rhr, berlin, steps = false)[day]!!, 0.0)
        assertEquals(60.0, DashboardDailyValues.summarize(rhr, DashboardMeasurement.RESTING_PULSE, berlin, day, day.plusDays(1))[day]!!, 0.0)
        val rhrInsight = TileInsightCalc.summarize(
            DashboardMeasurement.RESTING_PULSE,
            listOf(DayObservation(t1, 50), DayObservation(t2, 60), DayObservation(t3, 100)),
            DashboardDay(day, berlin), day.atTime(12, 0).atZone(berlin).toInstant(), emptyList(),
        )
        val rhrDescriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.RESTING_PULSE))!!
        val rhrStats = DashboardStatisticsCalculator.summarize(rhrDescriptor, rhrInsight, emptyMap(), day)
        assertEquals(60.0, rhrStats.todayAverage.value!!, 0.0)

        val steps = listOf(
            day.atTime(7, 0).atZone(berlin).toInstant() to 8000.0,
            day.atTime(11, 0).atZone(berlin).toInstant() to 200.0,
            day.atTime(12, 0).atZone(berlin).toInstant() to 500.0,
        )
        assertEquals(8000.0, DailyAggregation.group(steps, berlin, steps = true)[day]!!, 0.0)
        assertEquals(8000.0, DashboardDailyValues.summarize(steps, DashboardMeasurement.STEPS, berlin, day, day.plusDays(1))[day]!!, 0.0)

        val pulse = listOf(t1 to 50.0, t2 to 60.0, t3 to 100.0)
        assertEquals(70.0, DailyAggregation.aggregate(DashboardMeasurement.PULSE, listOf(50.0, 60.0, 100.0)), 0.0)
        assertEquals(70.0, DashboardDailyValues.summarize(pulse, DashboardMeasurement.PULSE, berlin, day, day.plusDays(1))[day]!!, 0.0)
    }

    @Test
    fun fiveMinuteRuleDropsDistinctSameValueMeasurementsAtInclusiveBoundary() {
        val liveAt = day.atTime(10, 0).atZone(berlin).toInstant()
        val atBoundary = liveAt.plusSeconds(300)
        val justOutside = liveAt.plusSeconds(301)
        // B6 requirement: equal value is NOT an identity proof; two genuine same-value measurements stay two.
        assertEquals(
            "distinct same-value live/FIT measurements at exactly 5 min must not be collapsed",
            2,
            DashboardPeriodReader.mergeLiveAndFit(listOf(liveAt to 60.0), listOf(atBoundary to 60.0)).size,
        )
        assertEquals(
            "outside the window both readings remain",
            2,
            DashboardPeriodReader.mergeLiveAndFit(listOf(liveAt to 60.0), listOf(justOutside to 60.0)).size,
        )
    }

    @Test
    fun fiveMinuteRuleWithMultipleCandidatesIsOrderAsymmetric() {
        val t = day.atTime(10, 0).atZone(berlin).toInstant()
        val liveOneFitTwo = DashboardPeriodReader.mergeLiveAndFit(
            listOf(t to 60.0), listOf(t.plusSeconds(120) to 60.0, t.plusSeconds(240) to 60.0),
        )
        val liveTwoFitOne = DashboardPeriodReader.mergeLiveAndFit(
            listOf(t to 60.0, t.plusSeconds(240) to 60.0), listOf(t.plusSeconds(120) to 60.0),
        )
        assertEquals("live=1/FIT=2 keeps $liveOneFitTwo, live=2/FIT=1 keeps $liveTwoFitOne", 3, liveOneFitTwo.size)
        assertEquals("live=2/FIT=1 must also keep all 3, got $liveTwoFitOne", 3, liveTwoFitOne.size)
    }

    @Test
    fun fiveMinuteRuleAcrossLocalMidnightChangesNextDayAverage() {
        val d1 = day
        val d2 = day.plusDays(1)
        val live = listOf(d1.atTime(23, 58).atZone(berlin).toInstant() to 60.0)
        val fit = listOf(
            d2.atTime(0, 2).atZone(berlin).toInstant() to 60.0,
            d2.atTime(12, 0).atZone(berlin).toInstant() to 70.0,
        )
        val merged = DashboardPeriodReader.mergeLiveAndFit(live, fit)
        val daily = DashboardDailyValues.summarize(merged, DashboardMeasurement.PULSE, berlin, d1, d2.plusDays(1))
        assertEquals("d2 has two distinct measurements 60 and 70 -> mean 65", 65.0, daily[d2]!!, 0.0)
    }

    @Test
    fun restingPulseMedianChangesWhenFiveMinuteRuleDropsSameValueReading() {
        val t0 = day.atTime(10, 0).atZone(berlin).toInstant()
        val live = listOf(t0 to 60.0, day.atTime(12, 0).atZone(berlin).toInstant() to 70.0)
        val fit = listOf(t0.plusSeconds(120) to 60.0)
        val rawMedian = DashboardDailyValues.summarize(live + fit, DashboardMeasurement.RESTING_PULSE, berlin, day, day.plusDays(1))[day]!!
        val mergedMedian = DashboardDailyValues.summarize(
            DashboardPeriodReader.mergeLiveAndFit(live, fit), DashboardMeasurement.RESTING_PULSE, berlin, day, day.plusDays(1),
        )[day]!!
        assertEquals("both real 60 readings -> median 60", 60.0, rawMedian, 0.0)
        assertEquals("heuristic drop would change median to 65", 60.0, mergedMedian, 0.0)
    }

    @Test
    fun periodCoverageCountsSingleSampleDayAsFullValidDayAndMeansAreSampleMeans() {
        val today = LocalDate.of(2026, 12, 28)
        val daily = mapOf(
            today.minusDays(1) to 60.0, // one sample only
            today.minusDays(2) to 60.0,
        )
        val stats = DashboardStatisticsCalculator.period(daily, today, 7)
        assertEquals(2, stats.validDays)
        assertEquals(2.0 / 7.0, stats.coverageFraction!!, 1e-9)
        val t = day.atTime(8, 0).atZone(berlin).toInstant()
        val insight = TileInsightCalc.summarize(
            DashboardMeasurement.PULSE,
            listOf(DayObservation(t, 50), DayObservation(t.plusSeconds(60), 50), DayObservation(t.plusSeconds(7200), 100)),
            DashboardDay(day, berlin), day.atTime(12, 0).atZone(berlin).toInstant(), emptyList(),
        )
        assertEquals("sample mean not time-weighted: (50+50+100)/3", 66.6666666667, insight.summaryAverage!!, 1e-6)
    }

    @Test
    fun applyCompatiblePreservesTargetOnlyAndIntersectsSharedOptions() {
        val result = DashboardTileCatalog.applyCompatible(
            DashboardTileCatalog.HEART,
            setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG),
            DashboardTileCatalog.STEPS,
            setOf(DashboardTileFeature.GOAL, DashboardTileFeature.GOAL_PROGRESS, DashboardTileFeature.WEEK_MIN),
        )
        assertEquals(
            setOf(DashboardTileFeature.WEEK_AVG, DashboardTileFeature.GOAL, DashboardTileFeature.GOAL_PROGRESS),
            result,
        )
        val special = DashboardTileCatalog.descriptor(DashboardTileCatalog.SLEEP)!!
        assertTrue(DashboardTileFeature.SLEEP_STAGES in special.supportedFeatures)
        assertTrue(DashboardTileFeature.SLEEP_ASSESSMENT in special.supportedFeatures)
        assertFalse(DashboardTileFeature.TODAY_MIN in special.supportedFeatures)
        val oxygen = DashboardTileCatalog.descriptor(DashboardTileCatalog.SPO2)!!
        assertTrue(DashboardTileFeature.SPO2_BANDS in oxygen.defaultFeatures)
    }
}

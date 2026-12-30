package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** #1418: pure daily/period aggregation semantics for gauge metrics and cumulative counters. */
class DashboardTileStatisticsTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val today = LocalDate.of(2026, 12, 28)
    private val day = DashboardDay(today, zone)
    private val now = today.atTime(12, 0).atZone(zone).toInstant()

    private fun insight(metric: DashboardMeasurement, points: List<DayObservation>, week: List<Double> = emptyList()) =
        TileInsightCalc.summarize(metric, points, day, now, week, minutesObserved = 30, availableMinutes = 720)

    private fun daily(vararg pairs: Pair<LocalDate, Double>) = pairs.toMap()

    @Test fun gaugeTodayStatisticsComeFromObservedValuesAndMissingDataIsNotZero() {
        val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.STRESS))!!
        val stats = DashboardStatisticsCalculator.summarize(
            descriptor,
            insight(DashboardMeasurement.STRESS, listOf(
                DayObservation(today.atTime(8, 0).atZone(zone).toInstant(), 20),
                DayObservation(today.atTime(9, 0).atZone(zone).toInstant(), 40),
                DayObservation(today.atTime(10, 0).atZone(zone).toInstant(), 60),
            )),
            dailyMap(), today, lastUpdated = now,
        )
        assertEquals(20.0, stats.todayMin.value!!, 0.0)
        assertEquals(40.0, stats.todayAverage.value!!, 0.0)
        assertEquals(60.0, stats.todayMax.value!!, 0.0)
        assertEquals(3, stats.todayCount)
        assertEquals(100.0 * 30 / 720, stats.coveragePercent!!, 0.0001)
        assertEquals(now, stats.lastUpdated)

        val empty = DashboardStatisticsCalculator.summarize(descriptor, insight(DashboardMeasurement.STRESS, emptyList()), dailyMap(), today)
        assertFalse(empty.todayMin.available); assertFalse(empty.todayAverage.available); assertFalse(empty.todayMax.available)
        assertNull(empty.current)
        assertTrue(empty.week.min.reason != null)
    }

    private fun dailyMap(): Map<LocalDate, Double> = emptyMap()

    @Test fun cumulativeCounterNeverExposesRawCounterMinAverageOrMaxAsConsumption() {
        val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.STEPS))!!
        val stats = DashboardStatisticsCalculator.summarize(
            descriptor,
            insight(DashboardMeasurement.STEPS, listOf(
                DayObservation(today.atTime(8, 0).atZone(zone).toInstant(), 500),
                DayObservation(today.atTime(10, 0).atZone(zone).toInstant(), 1500),
            )),
            daily(today.minusDays(1) to 8_000.0), today, goal = 10_000, goalProgress = 15.0,
        )
        assertEquals(1500.0, stats.current!!, 0.0)
        assertEquals(DashboardStatReason.CUMULATIVE_COUNTER, stats.todayMin.reason)
        assertEquals(DashboardStatReason.CUMULATIVE_COUNTER, stats.todayAverage.reason)
        assertEquals(DashboardStatReason.CUMULATIVE_COUNTER, stats.todayMax.reason)
        assertFalse(stats.todayAverage.available)
        assertEquals(8_000.0, stats.week.average.value!!, 0.0)
        assertEquals(10_000L, stats.goal)
    }

    @Test fun weekAndMonthUseOnlyCompleteLocalDaysBeforeTodayAndIgnoreMissingDays() {
        val values = daily(
            today to 999.0, // today's partial value must not enter complete-day windows
            today.minusDays(1) to 10.0,
            today.minusDays(2) to 20.0,
            today.minusDays(7) to 30.0,
            today.minusDays(8) to 40.0,
            today.minusDays(9) to 50.0,
            today.minusDays(30) to 60.0, // oldest of the 30 complete days before today
        )
        val week = DashboardStatisticsCalculator.period(values, today, 7)
        assertEquals(3, week.validDays); assertEquals(7, week.windowDays)
        assertEquals(10.0, week.min.value!!, 0.0); assertEquals(20.0, week.average.value!!, 0.0); assertEquals(30.0, week.max.value!!, 0.0)
        val month = DashboardStatisticsCalculator.period(values, today, 30)
        assertEquals(6, month.validDays)
        assertEquals(10.0, month.min.value!!, 0.0); assertEquals(60.0, month.max.value!!, 0.0)
        val comparison = DashboardStatisticsCalculator.comparison(values, today, 7)
        assertEquals(45.0, comparison.previousAverage.value!!, 0.0)
        assertEquals(-25.0, comparison.delta.value!!, 0.0)
        assertEquals(DashboardTrend.DOWN, comparison.trend)
    }

    @Test fun missingPreviousPeriodStaysUnavailableWithoutTrendDirection() {
        val comparison = DashboardStatisticsCalculator.comparison(
            daily(today.minusDays(1) to 10.0, today.minusDays(2) to 20.0, today.minusDays(3) to 30.0), today, 7
        )
        assertTrue(comparison.currentAverage.available)
        assertFalse(comparison.previousAverage.available)
        assertFalse(comparison.delta.available)
        assertNull(comparison.trend)
    }

    @Test fun dailyValueSummarizationDeduplicatesAndKeepsLocalCalendarDaysAcrossDst() {
        val spring = LocalDate.of(2026, 3, 29) // 23-hour DST day in Berlin
        val a = spring.atTime(0, 30).atZone(zone).toInstant()
        val b = spring.atTime(4, 30).atZone(zone).toInstant()
        val sameDaySharedByTimezone = LocalDate.of(2026, 3, 1).atTime(23, 30).atZone(ZoneId.of("UTC")).toInstant()
        val points = listOf(
            a to 10.0, a to 10.0, // exact duplicate counts once
            b to 20.0,
            sameDaySharedByTimezone to 30.0, // local Berlin date is already 2026-03-02
        )
        val out = DashboardDailyValues.summarize(points, DashboardMeasurement.PULSE, zone, LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 1))
        assertTrue("March 1 UTC 23:30 must not land on March 1 in Berlin", out.isEmpty())
        val march2 = DashboardDailyValues.summarize(points, DashboardMeasurement.PULSE, zone, LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 3))
        assertEquals(30.0, march2[LocalDate.of(2026, 3, 2)]!!, 0.0)
        val dstDay = DashboardDailyValues.summarize(points, DashboardMeasurement.PULSE, zone, spring, spring.plusDays(1))
        assertEquals(15.0, dstDay[spring]!!, 0.0)
    }

    @Test fun dailyValuesRejectConflictingTimestampsAndUseCanonicalCounterMaxAndRestingMedian() {
        val day1 = LocalDate.of(2026, 12, 26)
        val t1 = day1.atTime(8, 0).atZone(zone).toInstant()
        val t2 = day1.atTime(10, 0).atZone(zone).toInstant()
        val t3 = day1.atTime(12, 0).atZone(zone).toInstant()
        val gaugeConflict = DashboardDailyValues.summarize(
            listOf(t1 to 50.0, t1 to 60.0, t2 to 70.0), DashboardMeasurement.PULSE, zone, day1, day1.plusDays(1)
        )
        assertTrue(day1 !in gaugeConflict)
        // B1: consistent with DailyAggregation.group(steps=true): a mid-day reset never lowers the day's max.
        val cumulative = DashboardDailyValues.summarize(
            listOf(t1 to 8000.0, t2 to 200.0, t3 to 500.0), DashboardMeasurement.STEPS, zone, day1, day1.plusDays(1)
        )
        assertEquals(8000.0, cumulative[day1]!!, 0.0)
        assertEquals(
            DailyAggregation.group(listOf(t1 to 8000.0, t2 to 200.0, t3 to 500.0), zone, steps = true)[day1],
            cumulative[day1],
        )
        val validCumulative = DashboardDailyValues.summarize(
            listOf(t1 to 1000.0, t2 to 1500.0, t2 to 1500.0), DashboardMeasurement.STEPS, zone, day1, day1.plusDays(1)
        )
        assertEquals(1500.0, validCumulative[day1]!!, 0.0)
        // B1: resting pulse follows the existing daily median rule (50/60/100 -> 60), not the sample mean 70.
        val restingRows = listOf(t1 to 50.0, t2 to 60.0, t3 to 100.0)
        val resting = DashboardDailyValues.summarize(restingRows, DashboardMeasurement.RESTING_PULSE, zone, day1, day1.plusDays(1))
        assertEquals(DailyAggregation.group(restingRows, zone, steps = false)[day1], resting[day1])
        assertEquals(60.0, resting[day1]!!, 0.0)
        // Today's resting-pulse display average uses the same median rule.
        val todayInsight = insight(DashboardMeasurement.RESTING_PULSE, listOf(
            DayObservation(today.atTime(8, 0).atZone(zone).toInstant(), 50),
            DayObservation(today.atTime(9, 0).atZone(zone).toInstant(), 60),
            DayObservation(today.atTime(10, 0).atZone(zone).toInstant(), 100),
        ), week = emptyList())
        assertEquals(60.0, todayInsight.summaryAverage!!, 0.0)
    }

    @Test fun irregularCadenceUsesDocumentedSampleMeansEqualDayWeightingAndVisibleCoverage() {
        // B7: today's gauge mean is the documented sample mean; period mean weights each day with data equally.
        val d1 = today.minusDays(1)
        val d2 = today.minusDays(2)
        val t = d1.atTime(9, 0).atZone(zone).toInstant()
        val samples = listOf(t to 60.0, t.plusSeconds(60) to 60.0, t.plusSeconds(120) to 60.0) +
            listOf(
                today.atTime(8, 0).atZone(zone).toInstant() to 70.0,
                today.atTime(9, 0).atZone(zone).toInstant() to 90.0,
            )
        val daily = DashboardDailyValues.summarize(samples, DashboardMeasurement.PULSE, zone, d2, today)
        assertEquals(60.0, daily[d1]!!, 0.0)
        val period = DashboardStatisticsCalculator.period(daily, today, 7)
        assertEquals(1, period.validDays)
        assertEquals(1.0 / 7.0, period.coverageFraction!!, 1e-9)
        assertEquals(60.0, period.average.value!!, 0.0)
        val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
        val insight = insight(DashboardMeasurement.PULSE, listOf(
            DayObservation(today.atTime(8, 0).atZone(zone).toInstant(), 70),
            DayObservation(today.atTime(9, 0).atZone(zone).toInstant(), 90),
        ))
        val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, daily, today)
        assertEquals(80.0, stats.todayAverage.value!!, 0.0)
        assertEquals(60.0, stats.week.average.value!!, 0.0)
        assertEquals(1, stats.week.validDays)
        assertEquals(7, stats.week.windowDays)
    }

    @Test fun liveAndFitEqualValuesWithoutSharedIdentityStayDistinctEvenAtExactSameInstant() {
        val day = LocalDate.of(2026, 12, 25)
        val liveAt = day.atTime(10, 0).atZone(zone).toInstant()
        val live = listOf(liveAt to 70.0, liveAt.plusSeconds(600) to 80.0)
        // B6/N8: live (reception clock) and FIT (measurement clock) have no shared sample/device identity; equal values
        // at different timestamps are distinct real measurements, even 3 minutes apart.
        val fit = listOf(liveAt.plusSeconds(180) to 70.0)
        val merged = DashboardPeriodReader.mergeLiveAndFit(DashboardMeasurement.PULSE, zone, live, fit)
        assertEquals(3, merged.size)
        assertEquals((70.0 + 80.0 + 70.0) / 3.0, merged.map { it.second }.average(), 1e-9)
        // Different value at nearby time is also kept.
        assertEquals(3, DashboardPeriodReader.mergeLiveAndFit(
            DashboardMeasurement.PULSE, zone, live, listOf(liveAt.plusSeconds(180) to 71.0),
        ).size)
        // Cross-source identity is not proven by equal instant+value: no entry is removed.
        assertEquals(
            "exact (instant, value) live/FIT entries remain distinct without shared identity",
            3,
            DashboardPeriodReader.mergeLiveAndFit(
                DashboardMeasurement.PULSE, zone, listOf(liveAt to 70.0), listOf(liveAt to 70.0, liveAt.plusSeconds(300) to 70.0),
            ).size,
        )
        assertEquals(
            "ambiguous multiple candidates are all kept",
            3,
            DashboardPeriodReader.mergeLiveAndFit(
                DashboardMeasurement.PULSE, zone,
                listOf(liveAt to 70.0),
                listOf(liveAt.plusSeconds(120) to 70.0, liveAt.plusSeconds(240) to 70.0),
            ).size,
        )
        assertEquals(
            "resting pulse keeps distinct raw readings",
            3,
            DashboardPeriodReader.mergeLiveAndFit(
                DashboardMeasurement.RESTING_PULSE, zone,
                listOf(liveAt to 60.0, liveAt.plusSeconds(7200) to 70.0),
                listOf(liveAt.plusSeconds(120) to 60.0),
            ).size,
        )
        val nextDay = day.plusDays(1)
        assertEquals(
            "local-midnight crossing keeps both measurements",
            2,
            DashboardPeriodReader.mergeLiveAndFit(
                DashboardMeasurement.PULSE, zone,
                listOf(day.atTime(23, 58).atZone(zone).toInstant() to 60.0),
                listOf(nextDay.atTime(0, 2).atZone(zone).toInstant() to 60.0),
            ).size,
        )
    }

    @Test fun identicalDuplicatesAndConflictingDuplicateSemanticsStayDeterministic() {
        val d = LocalDate.of(2026, 12, 27)
        val t = d.atTime(9, 0).atZone(zone).toInstant()
        val gauge = DashboardDailyValues.summarize(
            listOf(t to 50.0, t to 50.0, t.plusSeconds(600) to 70.0), DashboardMeasurement.OXYGEN, zone, d, d.plusDays(1)
        )
        assertEquals(60.0, gauge[d]!!, 0.0)
        val reversedConflict = listOf(t to 50.0, t to 60.0).reversed()
        assertTrue(DashboardDailyValues.summarize(reversedConflict, DashboardMeasurement.OXYGEN, zone, d, d.plusDays(1)).isEmpty())
    }
}

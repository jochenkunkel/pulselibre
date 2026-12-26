package de.pulselibre

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class WeekSummaryTest {
    private val today = LocalDate.of(2026, 11, 20)
    private fun d(back: Long) = today.minusDays(back)
    private val fmt: (Double) -> String = { Math.round(it).toString() }

    @Test fun averagesOnlyCoverDaysWithDataAndMissingDaysAreNeverZero() {
        val steps = mapOf(d(1) to 8000.0, d(2) to 6000.0, d(4) to 10000.0)
        val r = WeekSummary.build(steps, emptyMap(), today, null, format = fmt)
        assertEquals("8000", r.rows[0].value)
        assertEquals(3, r.rows[0].validDays)
        assertEquals("3 von 7 Tagen", r.rows[0].coverage())
        assertTrue(r.rows[1].value!!.startsWith("24000"))
    }

    @Test fun todayAndOlderThanSevenDaysAreExcluded() {
        val steps = mapOf(today to 99999.0, d(8) to 99999.0, d(7) to 1000.0)
        val r = WeekSummary.build(steps, emptyMap(), today, null, format = fmt)
        assertEquals("1000", r.rows[0].value)
        assertEquals(1, r.rows[0].validDays)
    }

    @Test fun noDataIsStatedNotShownAsZero() {
        val r = WeekSummary.build(emptyMap(), emptyMap(), today, 8000, format = fmt)
        assertTrue(r.rows.all { it.value == null && it.validDays == 0 })
        assertEquals("Ø Schritte pro Tag: keine Daten", r.rows[0].text())
        assertNull(r.rows[0].detail)
    }

    @Test fun restingPulseUsesOnlyReportedPositiveValues() {
        val rest = mapOf(d(1) to 58.0, d(2) to 0.0, d(3) to Double.NaN, d(5) to 62.0)
        val r = WeekSummary.build(emptyMap(), rest, today, null, format = fmt)
        assertEquals("60 bpm", r.rows[2].value)
        assertEquals(2, r.rows[2].validDays)
    }

    @Test fun goalStatementCountsDaysAtOrAboveGoalOverDaysWithData() {
        val steps = mapOf(d(1) to 8100.0, d(2) to 8099.0, d(3) to 9000.0)
        val r = WeekSummary.build(steps, emptyMap(), today, 8100, format = fmt)
        assertEquals("Ziel (8100) erreicht an 2 von 3 Tagen mit Daten.", r.rows[0].detail)
        assertNull(WeekSummary.build(steps, emptyMap(), today, null, format = fmt).rows[0].detail)
    }

    @Test fun unavailableMetricsAreNamedWithReason() {
        assertTrue(WeekSummary.UNAVAILABLE.contains("Schlafdauer") && WeekSummary.UNAVAILABLE.contains("Ohne Tageswerte"))
    }

    // #329: band stress (FIT, device scale) as a daily series; days without band values are missing, not 0.
    @Test fun bandStressDailyMeanCoversOnlyDaysWithValues() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
        val daily = WeekSummary.dailyMean(listOf(at(d(1), 8) to 20.0, at(d(1), 9) to 40.0, at(d(3), 22) to 60.0,
            at(d(2), 10) to 0.0, at(d(2), 11) to -1.0), zone)
        assertEquals(mapOf(d(1) to 30.0, d(3) to 60.0), daily)
        val r = WeekSummary.build(emptyMap(), emptyMap(), today, null, daily, format = fmt)
        val row = r.rows.single { it.label == WeekSummary.STRESS_LABEL }
        assertEquals("45", row.value)
        assertEquals(2, row.validDays)
        assertFalse(r.unavailable.contains("Stress"))
    }

    // #329: active calories per day from the band counters; a non-monotonic day is left out, never estimated.
    @Test fun bandActiveCaloriesPerDayOnlyFromMonotonicDays() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
        val midnight = d(1).atStartOfDay(zone).toInstant().toEpochMilli() // closing record of d(2)
        val samples = listOf(
            MonitoringDailyTotals.Sample(at(d(2), 9), 6, 100.0), MonitoringDailyTotals.Sample(midnight, 6, 300.0),
            MonitoringDailyTotals.Sample(at(d(2), 10), 0, 50.0),
            MonitoringDailyTotals.Sample(at(d(3), 9), 6, 200.0), MonitoringDailyTotals.Sample(at(d(3), 10), 6, 150.0))
        val daily = WeekSummary.activeKcalDaily(samples, zone)
        assertEquals(mapOf(d(2) to 350.0), daily)
        val row = WeekSummary.build(emptyMap(), emptyMap(), today, null, activeKcalDaily = daily, format = fmt)
            .rows.single { it.label == WeekSummary.ACTIVE_KCAL_LABEL }
        assertEquals("350 kcal", row.value)
        assertEquals(1, row.validDays)
        assertFalse(WeekSummary.UNAVAILABLE.contains("Kalorien"))
    }
    @Test fun dailySeriesRetainsSevenCalendarDaysAndExplicitZero() {
        val series = WeekSummary.dailySeries(
            mapOf(d(7) to 0.0, d(5) to 15.0, d(3) to Double.NaN, today to 900.0, d(8) to 900.0), today)
        assertEquals(7, series.size)
        assertEquals(d(7), series.first().first)
        assertEquals(0.0, series.first().second!!, 0.0)
        assertNull(series[1].second)
        assertEquals(15.0, series[2].second!!, 0.0)
        assertNull(series[4].second)
        assertEquals(d(1), series.last().first)
    }


    // #329: verified against Garmin Connect (27.-29.11.2026): distinct records summed per local day, total = moderate + 2 x vigorous.
    @Test fun intensityMinutesSumDistinctRecordsPerLocalDayAndDoubleVigorous() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        fun at(day: Int, h: Int, m: Int) = java.time.ZonedDateTime.of(2026, 11, day, h, m, 0, 0, zone).toInstant().toEpochMilli()
        val moderate = listOf(at(27, 10, 0) to 5.0, at(27, 10, 0) to 5.0, at(27, 23, 59) to 3.0, at(28, 0, 0) to 4.0)
        val vigorous = listOf(at(27, 11, 0) to 2.0, at(29, 9, 0) to 1.0)
        val r = WeekSummary.intensityDaily(moderate, vigorous, zone)
        assertEquals(12.0, r[java.time.LocalDate.of(2026, 11, 27)]!!, 0.0) // 5 + 3 (duplicate once) + 2 x 2
        assertEquals(4.0, r[java.time.LocalDate.of(2026, 11, 28)]!!, 0.0)  // midnight belongs to the new day
        assertEquals(2.0, r[java.time.LocalDate.of(2026, 11, 29)]!!, 0.0)  // vigorous only
    }

    @Test fun intensityDayWithConflictingRecordIsMissingNotGuessed() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        val t = java.time.ZonedDateTime.of(2026, 11, 27, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertTrue(WeekSummary.intensityDaily(listOf(t to 5.0, t to 6.0), emptyList(), zone).isEmpty())
    }
}

class WeekSummaryActiveMinutesTest {
    private val zone = java.time.ZoneId.of("Europe/Berlin")
    @org.junit.Test fun activeMinutesUseModeratePlusVigorousWithoutIntensityWeighting() {
        val t = java.time.Instant.parse("2026-12-25T10:00:00Z").toEpochMilli()
        val moderate = listOf(t to 20.0, t to 20.0, t + 60_000 to 15.0)
        val vigorous = listOf(t + 120_000 to 10.0)
        val active = WeekSummary.activeMinutesDaily(moderate, vigorous, zone)
        val intensity = WeekSummary.intensityDaily(moderate, vigorous, zone)
        val day = java.time.Instant.ofEpochMilli(t).atZone(zone).toLocalDate()
        org.junit.Assert.assertEquals(45.0, active[day]!!, 0.0)
        org.junit.Assert.assertEquals(55.0, intensity[day]!!, 0.0)
    }

    @org.junit.Test fun ambiguousTimeRemainsMissingForActiveMinutes() {
        val t = java.time.Instant.parse("2026-12-25T10:00:00Z").toEpochMilli()
        val active = WeekSummary.activeMinutesDaily(listOf(t to 10.0, t to 12.0), emptyList(), zone)
        org.junit.Assert.assertTrue(active.isEmpty())
    }
}

class WeekSummaryHistoricalGoalTest {
    private val today = LocalDate.of(2026, 11, 20)
    private fun d(back: Long) = today.minusDays(back)
    @org.junit.Test fun dailyGoalResolverDoesNotApplyOneCurrentGoalToAllDaysAndReportsVaryingGoals() {
        val steps = mapOf(d(1) to 12_000.0, d(2) to 11_000.0, d(3) to 16_000.0, d(4) to 20_000.0)
        val goals = mapOf(d(1) to 12_000, d(2) to 12_000, d(3) to 15_000)
        val result = WeekSummary.build(steps, emptyMap(), today, null, stepGoalForDay = { goals[it] }, format = { Math.round(it).toString() })
        val detail = result.rows[0].detail!!
        org.junit.Assert.assertTrue(detail, detail.contains("Jeweiliges Tagesziel erreicht an 2 von 3 Tagen mit Daten."))
        // No own goal history -> no statement, missing goal days are not counted as failures.
        val none = WeekSummary.build(steps, emptyMap(), today, null, stepGoalForDay = { null }, format = { Math.round(it).toString() })
        org.junit.Assert.assertNull(none.rows[0].detail)
        val constant = WeekSummary.build(mapOf(d(1) to 8100.0, d(2) to 8099.0), emptyMap(), today, null,
            stepGoalForDay = { 8100 }, format = { Math.round(it).toString() })
        org.junit.Assert.assertEquals("Ziel (8100) erreicht an 1 von 2 Tagen mit Daten.", constant.rows[0].detail)
    }
}

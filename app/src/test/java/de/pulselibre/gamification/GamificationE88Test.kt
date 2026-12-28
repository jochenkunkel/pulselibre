package de.pulselibre.gamification

import de.pulselibre.MonitoringDailyTotals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** G8.8-E: future in-day readings and frozen-zone aggregation of cumulative day counters. */
class GamificationE88Test {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val newYork = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 3, 29)

    private fun at(day: LocalDate, hour: Int, minute: Int = 0, zone: ZoneId = berlin): Instant =
        day.atTime(hour, minute).atZone(zone).toInstant()

    private fun ms(day: LocalDate, hour: Int, minute: Int = 0, zone: ZoneId = berlin): Long =
        at(day, hour, minute, zone).toEpochMilli()

    @Test fun futureReadingsWithinTodayNeverCountForStepsCaloriesOrMinutes() {
        val now = ms(today, 10)
        val rows = listOf(at(today, 9) to 5_000.0, at(today, 11) to 12_000.0)
        val steps = DatabaseGamificationReadPort.stepsByDay(
            completeRows = rows, withTodayRows = rows,
            from = today, to = today, today = today, zone = berlin, nowEpochMs = now,
        ).getValue(today)
        assertEquals(5_000.0, steps.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, steps.completeness)

        val startClose = MonitoringDailyTotals.Sample(ms(today, 0), 0, 10.0)
        val kcalSamples = listOf(
            startClose,
            MonitoringDailyTotals.Sample(ms(today, 9), 0, 300.0),
            MonitoringDailyTotals.Sample(ms(today, 11), 0, 900.0),
        )
        val kcal = DatabaseGamificationReadPort.activeCaloriesByDay(
            kcalSamples, today, today, today, berlin, nowEpochMs = now,
        ).getValue(today)
        assertEquals(300.0, kcal.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, kcal.completeness)

        val minutes = DatabaseGamificationReadPort.activeMinutesByDay(
            moderate = listOf(ms(today, 9) to 20.0, ms(today, 11) to 80.0),
            vigorous = listOf(ms(today, 9) to 5.0, ms(today, 11) to 40.0),
            from = today, to = today, today = today, zone = berlin, nowEpochMs = now,
        ).getValue(today)
        assertEquals(25.0, minutes.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, minutes.completeness)
    }

    @Test fun counterDecreaseInsideRequestedDayIsUnknownNotHighestValue() {
        val rows = listOf(at(today, 6) to 12_000.0, at(today, 19) to 100.0)
        val day = DatabaseGamificationReadPort.stepsByDay(
            completeRows = rows, withTodayRows = rows,
            from = today, to = today, today = today, zone = berlin,
        ).getValue(today)
        assertNull(day.value)
        assertEquals(DayCompleteness.UNKNOWN, day.completeness)
    }

    @Test fun crossZoneCumulativeStepsAreNotAssignedByTimestampConversionWithoutClosure() {
        // 00:30 UTC on 29 March is 20:30 on 28 March in New York, but the counter runs on Berlin local days.
        val instant = at(today, 0, 30, ZoneId.of("UTC"))
        val rows = listOf(instant to 12_000.0)
        val ny = DatabaseGamificationReadPort.stepsByDay(
            completeRows = rows, withTodayRows = rows,
            from = today.minusDays(1), to = today, today = today, zone = newYork,
            nowEpochMs = ms(today, 12), deviceZone = berlin,
        ).getValue(today.minusDays(1))
        assertNull(ny.value)
        assertEquals(DayCompleteness.UNKNOWN, ny.completeness)

        // With an explicit source day closure the certified day remains usable.
        val certified = DatabaseGamificationReadPort.stepsByDay(
            completeRows = rows, withTodayRows = rows,
            from = today.minusDays(1), to = today, today = today, zone = newYork,
            stepDayClosures = listOf(instant), nowEpochMs = ms(today, 12), deviceZone = berlin,
        ).getValue(today.minusDays(1))
        assertEquals(12_000.0, certified.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, certified.completeness)
    }

    @Test
    fun frozenZoneCaloriesNeedLocalResetBoundaryProofAcrossTravelAndDst() {
        // Berlin 29 March 2026 is DST spring-forward day (23 h). 04:30 local and midnight closing record.
        val start = MonitoringDailyTotals.Sample(ms(today, 0), 0, 10.0)
        val samples = listOf(
            start,
            MonitoringDailyTotals.Sample(at(today, 4, 30).toEpochMilli(), 0, 200.0),
            MonitoringDailyTotals.Sample(ms(today.plusDays(1), 0), 0, 500.0),
        )
        val berlinDay = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples, today, today, today.plusDays(1), berlin,
        ).getValue(today)
        assertEquals(500.0, berlinDay.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, berlinDay.completeness)

        // Same samples interpreted in frozen New York: no NY-local closing record and no NY reset proof.
        val nyDay = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples, today, today, today.plusDays(1), newYork,
        ).getValue(today)
        assertNull(nyDay.value)
        assertEquals(DayCompleteness.UNKNOWN, nyDay.completeness)

        // Without a start or end boundary even the aligned zone cannot prove the day's counter assignment.
        val noStart = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples.drop(1).dropLast(1), today, today, today.plusDays(1), berlin,
        ).getValue(today)
        assertNull(noStart.value)
        assertEquals(DayCompleteness.UNKNOWN, noStart.completeness)
    }

    @Test
    fun utcMidnightRecordInsideBerlinDayIsNotTreatedAsResetMarker() {
        // On 29 March (CEST) 00:00 UTC is 02:00 Berlin, not local midnight. A lower reading after it makes the
        // counter non-monotonic inside the requested day, so the day stays UNKNOWN instead of guessing a reset.
        val samples = listOf(
            MonitoringDailyTotals.Sample(ms(today, 0), 0, 10.0),
            MonitoringDailyTotals.Sample(Instant.parse("2026-03-29T00:00:00Z").toEpochMilli(), 0, 400.0),
            MonitoringDailyTotals.Sample(ms(today, 10), 0, 300.0),
            MonitoringDailyTotals.Sample(ms(today.plusDays(1), 0), 0, 500.0),
        )
        val day = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples, today, today, today.plusDays(1), berlin,
        ).getValue(today)
        assertNull(day.value)
        assertEquals(DayCompleteness.UNKNOWN, day.completeness)
    }
}

package de.pulselibre.gamification

import de.pulselibre.MonitoringDailyTotals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class GamificationAdapterTest {
    private val zone = ZoneId.of("Europe/Berlin")

    @Test fun latestGoalPerDayUsesLatestReadingAndRejectsConflictsOrInvalidValues() {
        val day = "2026-12-25"
        val rows = listOf(
            Instant.parse("2026-12-25T06:00:00Z") to 8_000.0,
            Instant.parse("2026-12-25T10:00:00Z") to 10_000.0,
            Instant.parse("2026-12-24T06:00:00Z") to 9_000.0,
            Instant.parse("2026-12-24T10:00:00Z") to 12_000.0,
            Instant.parse("2026-12-24T10:00:00Z") to 12_500.0, // conflict at latest instant
            Instant.parse("2026-12-23T10:00:00Z") to 0.0, // invalid sentinel, ignored
            Instant.parse("2026-12-23T11:00:00Z") to Double.NaN,
        )
        val result = DatabaseGamificationReadPort.latestGoalPerDay(rows, zone)
        assertEquals(mapOf(java.time.LocalDate.parse(day) to 10_000), result)
        assertTrue(java.time.LocalDate.parse("2026-12-24") !in result)
        assertTrue(java.time.LocalDate.parse("2026-12-23") !in result)
    }

    @Test fun latestGoalPerDayKeepsSameInstantDuplicateValue() {
        val rows = listOf(
            Instant.parse("2026-12-25T10:00:00Z") to 10_000.0,
            Instant.parse("2026-12-25T10:00:00Z") to 10_000.0,
        )
        assertEquals(mapOf(java.time.LocalDate.parse("2026-12-25") to 10_000), DatabaseGamificationReadPort.latestGoalPerDay(rows, zone))
    }

    @Test fun stepsByDayUsesRequestedFrozenZoneAcrossTravelAndDstBoundaries() {
        // 23:30 UTC on 1 March is already 2 March in Berlin but still 1 March in New York.
        val instant = Instant.parse("2026-03-01T23:30:00Z")
        val rows = listOf(instant to 8_000.0)
        val berlin = DatabaseGamificationReadPort.stepsByDay(
            completeRows = rows, withTodayRows = rows,
            from = LocalDate.of(2026, 3, 2), to = LocalDate.of(2026, 3, 2),
            today = LocalDate.of(2026, 3, 3), zone = ZoneId.of("Europe/Berlin"),
        )
        assertEquals(8_000.0, berlin.getValue(LocalDate.of(2026, 3, 2)).value!!, 0.0)
        // A row inside the historical query window alone is not a certified complete day.
        assertEquals(DayCompleteness.PARTIAL, berlin.getValue(LocalDate.of(2026, 3, 2)).completeness)
        val certified = DatabaseGamificationReadPort.stepsByDay(
            completeRows = rows, withTodayRows = rows,
            from = LocalDate.of(2026, 3, 2), to = LocalDate.of(2026, 3, 2),
            today = LocalDate.of(2026, 3, 3), zone = ZoneId.of("Europe/Berlin"),
            stepDayClosures = listOf(instant),
        )
        assertEquals(DayCompleteness.COMPLETE, certified.getValue(LocalDate.of(2026, 3, 2)).completeness)
        val newYork = DatabaseGamificationReadPort.stepsByDay(
            completeRows = rows, withTodayRows = rows,
            from = LocalDate.of(2026, 3, 2), to = LocalDate.of(2026, 3, 2),
            today = LocalDate.of(2026, 3, 3), zone = ZoneId.of("America/New_York"),
        )
        assertEquals(0, newYork.size)

        // DST spring day (29 March 2026 in Berlin) and autumn day (25 October 2026) remain local calendar days.
        val springInstant = Instant.parse("2026-03-28T23:30:00Z") // 00:30 CET on 29 March
        val spring = DatabaseGamificationReadPort.stepsByDay(
            completeRows = listOf(springInstant to 12_000.0), withTodayRows = emptyList(),
            from = LocalDate.of(2026, 3, 29), to = LocalDate.of(2026, 3, 29),
            today = LocalDate.of(2026, 3, 30), zone = zone,
        )
        assertEquals(12_000.0, spring.getValue(LocalDate.of(2026, 3, 29)).value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, spring.getValue(LocalDate.of(2026, 3, 29)).completeness)
        val fallInstant = Instant.parse("2026-10-24T22:30:00Z") // 00:30 CEST on 25 October
        val fall = DatabaseGamificationReadPort.stepsByDay(
            completeRows = emptyList(), withTodayRows = listOf(fallInstant to 9_000.0),
            from = LocalDate.of(2026, 10, 25), to = LocalDate.of(2026, 10, 25),
            today = LocalDate.of(2026, 10, 25), zone = zone,
        )
        assertEquals(9_000.0, fall.getValue(LocalDate.of(2026, 10, 25)).value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, fall.getValue(LocalDate.of(2026, 10, 25)).completeness)
    }

    @Test fun activeCaloriesUseRequestedZoneAndMidnightClosingRecordAcrossDst() {
        // A start-boundary record at 29 March 00:00 Berlin (28 March 23:00 UTC) and the closing record at
        // 30 March 00:00 Berlin (29 March 22:00 CEST) prove the complete Berlin-local day across spring-forward.
        val samples = listOf(
            MonitoringDailyTotals.Sample(Instant.parse("2026-03-28T23:00:00Z").toEpochMilli(), 0, 10.0),
            MonitoringDailyTotals.Sample(Instant.parse("2026-03-29T02:30:00Z").toEpochMilli(), 0, 200.0),
            MonitoringDailyTotals.Sample(Instant.parse("2026-03-29T22:00:00Z").toEpochMilli(), 0, 500.0),
        )
        val berlin = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples, LocalDate.of(2026, 3, 28), LocalDate.of(2026, 3, 30),
            today = LocalDate.of(2026, 3, 30), zone = zone,
        )
        assertEquals(500.0, berlin.getValue(LocalDate.of(2026, 3, 29)).value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, berlin.getValue(LocalDate.of(2026, 3, 29)).completeness)
        // A closing record alone without a reliable start boundary is not a completed day.
        val noStart = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples.drop(1), LocalDate.of(2026, 3, 28), LocalDate.of(2026, 3, 30),
            today = LocalDate.of(2026, 3, 30), zone = zone,
        )
        assertNull(noStart.getValue(LocalDate.of(2026, 3, 29)).value)
        assertEquals(DayCompleteness.UNKNOWN, noStart.getValue(LocalDate.of(2026, 3, 29)).completeness)
        // The same counter samples in New York are not NY-local days: the 22:00 UTC closing record is 18:00 in
        // New York and belongs to a Berlin-local midnight cycle. Timestamp conversion alone must not assign the
        // whole cumulative day counter to a frozen NY calendar day, so those days stay UNKNOWN.
        val ny = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples, LocalDate.of(2026, 3, 28), LocalDate.of(2026, 3, 30),
            today = LocalDate.of(2026, 3, 30), zone = ZoneId.of("America/New_York"), deviceZone = zone,
        )
        assertNull(ny.getValue(LocalDate.of(2026, 3, 29)).value)
        assertNull(ny.getValue(LocalDate.of(2026, 3, 28)).value)
        assertEquals(DayCompleteness.UNKNOWN, ny.getValue(LocalDate.of(2026, 3, 29)).completeness)
        assertEquals(DayCompleteness.UNKNOWN, ny.getValue(LocalDate.of(2026, 3, 28)).completeness)
    }

    @Test fun sharePaletteMatchesActivityShareImage() {
        val share = GamificationShareImage
        assertEquals(1080, share.W)
        assertEquals(1350, share.H)
    }
}

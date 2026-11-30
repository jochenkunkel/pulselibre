package de.pulselibre

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class MonitoringDailyTotalsTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private fun at(d: Int, h: Int) = LocalDate.of(2026, 11, d).atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
    private fun s(d: Int, h: Int, type: Int, v: Double) = MonitoringDailyTotals.Sample(at(d, h), type, v)

    @Test fun lastValuePerTypeIsSummedNeverAllValues() {
        // generic (0) 603 -> 717, walking (6) 369 -> 761, as in the real file; repeated carry-over value at the file start.
        val t = MonitoringDailyTotals.totals(listOf(s(27, 6, 0, 603.0), s(27, 9, 0, 717.0), s(27, 9, 0, 717.0),
            s(27, 6, 6, 369.0), s(27, 14, 6, 761.0)), zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
        val day = t.getValue(LocalDate.of(2026, 11, 27))
        assertEquals(717.0 + 761.0, day.total, 0.0)
        assertEquals(2, day.activityTypes)
        assertTrue(day.monotonic)
    }

    @Test fun daysAreSeparatedAndDecreaseIsFlagged() {
        val t = MonitoringDailyTotals.totals(listOf(s(26, 22, 0, 900.0), s(27, 1, 0, 10.0), s(27, 3, 0, 5.0)),
            zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
        assertEquals(900.0, t.getValue(LocalDate.of(2026, 11, 26)).total, 0.0)
        assertFalse(t.getValue(LocalDate.of(2026, 11, 27)).monotonic) // counter fell within the day: do not show
    }

    @Test fun invalidValuesAreIgnored() {
        val t = MonitoringDailyTotals.totals(listOf(s(27, 8, 0, Double.NaN), s(27, 9, 0, -1.0), s(27, 10, 0, 50.0)),
            zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
        assertEquals(50.0, t.getValue(LocalDate.of(2026, 11, 27)).total, 0.0)
    }

    @Test fun recordAtMidnightClosesThePreviousDay() {
        // S10 28.11.: walking 1427 at 23:49, 1427 again stamped 00:00 (closing record), then 3 at 07:34
        val midnight = LocalDate.of(2026, 11, 28).atStartOfDay(zone).toInstant().toEpochMilli()
        val t = MonitoringDailyTotals.totals(listOf(s(27, 23, 6, 1427.0), MonitoringDailyTotals.Sample(midnight, 6, 1427.0),
            MonitoringDailyTotals.Sample(midnight, 0, 193.0), s(28, 7, 6, 3.0)), zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
        assertEquals(1427.0 + 193.0, t.getValue(LocalDate.of(2026, 11, 27)).total, 0.0)
        val today = t.getValue(LocalDate.of(2026, 11, 28))
        assertEquals(3.0, today.total, 0.0)
        assertTrue(today.monotonic)
    }
    @Test fun daylightSavingSpringForwardUsesLocalDayNotFixedHours() {
        val march = LocalDate.of(2026, 3, 29)
        val before = march.minusDays(1).atTime(23, 30).atZone(zone).toInstant().toEpochMilli()
        val closing = march.atStartOfDay(zone).toInstant().toEpochMilli()
        val afterJump = march.atTime(3, 30).atZone(zone).toInstant().toEpochMilli()
        val t = MonitoringDailyTotals.totals(listOf(
            MonitoringDailyTotals.Sample(before, 6, 12.0),
            MonitoringDailyTotals.Sample(closing, 6, 12.0),
            MonitoringDailyTotals.Sample(afterJump, 6, 0.0)
        ), zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
        assertEquals(12.0, t.getValue(march.minusDays(1)).total, 0.0)
        assertEquals(0.0, t.getValue(march).total, 0.0)
        assertTrue(t.getValue(march).monotonic)
    }

    @Test fun daylightSavingFallBackRetainsBothRepeatedHours() {
        val day = LocalDate.of(2026, 10, 25)
        val first = java.time.ZonedDateTime.of(day, java.time.LocalTime.of(2, 30), zone)
            .withEarlierOffsetAtOverlap().toInstant().toEpochMilli()
        val second = java.time.ZonedDateTime.of(day, java.time.LocalTime.of(2, 30), zone)
            .withLaterOffsetAtOverlap().toInstant().toEpochMilli()
        assertTrue(second > first)
        val t = MonitoringDailyTotals.totals(listOf(
            MonitoringDailyTotals.Sample(first, 6, 5.0),
            MonitoringDailyTotals.Sample(second, 6, 8.0)
        ), zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
        assertEquals(8.0, t.getValue(day).total, 0.0)
        assertTrue(t.getValue(day).monotonic)
    }

    @Test fun decreasingCountersAreExcludedFromWeekSeries() {
        val today = LocalDate.of(2026, 11, 30)
        val samples = listOf(s(27, 8, 6, 30.0), s(27, 9, 6, 10.0),
            s(28, 8, 6, 0.0), s(29, 8, 6, 7.0))
        val values = WeekSummary.activeKcalDaily(samples, zone)
        val series = WeekSummary.dailySeries(values, today)
        assertEquals(7, series.size)
        assertNull(series.first { it.first == LocalDate.of(2026, 11, 27) }.second)
        assertEquals(0.0, series.first { it.first == LocalDate.of(2026, 11, 28) }.second!!, 0.0)
        assertEquals(7.0, series.first { it.first == LocalDate.of(2026, 11, 29) }.second!!, 0.0)
        assertNull(series.first { it.first == LocalDate.of(2026, 11, 26) }.second)
    }

}

package de.pulselibre.datenaggregation

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyCounterAggregationTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private fun ms(day: LocalDate, hour: Int): Long =
        day.atTime(hour, 0).atZone(berlin).toInstant().toEpochMilli()
    private fun sample(day: LocalDate, hour: Int, group: Int, value: Double) =
        DailyCounterAggregation.Sample(ms(day, hour), group, value)

    @Test fun lastValuePerGroupIsSummedAndMidnightClosesPreviousDay() {
        val day = LocalDate.of(2026, 11, 27)
        val midnight = LocalDate.of(2026, 11, 28).atStartOfDay(berlin).toInstant().toEpochMilli()
        val totals = DailyCounterAggregation.totals(
            listOf(
                sample(day, 6, 0, 603.0),
                sample(day, 9, 0, 717.0),
                sample(day, 9, 0, 717.0),
                sample(day, 8, 6, 369.0),
                sample(day, 14, 6, 761.0),
                DailyCounterAggregation.Sample(midnight, 6, 761.0),
                DailyCounterAggregation.Sample(midnight, 0, 717.0),
                sample(LocalDate.of(2026, 11, 28), 7, 6, 3.0),
            ),
            berlin,
            DailyCounterAggregation.Reset.LOCAL_MIDNIGHT,
        )
        val total = totals.getValue(day)
        assertEquals(717.0 + 761.0, total.total, 0.0)
        assertEquals(2, total.groupCount)
        assertTrue(total.monotonic)
        assertTrue("midnight closing record present for both groups", total.closed)
        assertTrue("start marker present for next local day", totals.getValue(LocalDate.of(2026, 11, 28)).startClosed)
    }

    @Test fun decreaseWithinDayIsMarkedNonMonotonicAndMissingDaysStayAbsent() {
        val day = LocalDate.of(2026, 11, 27)
        val totals = DailyCounterAggregation.totals(
            listOf(sample(day, 8, 0, 8000.0), sample(day, 9, 0, 200.0), sample(day, 10, 0, 500.0)),
            berlin,
            DailyCounterAggregation.Reset.LOCAL_MIDNIGHT,
        )
        val total = totals.getValue(day)
        assertFalse(total.monotonic)
        assertEquals(500.0, total.total, 0.0)
        assertFalse(totals.containsKey(LocalDate.of(2026, 11, 26)))
    }

    @Test fun invalidValuesAreIgnoredAndDstDaysUseLocalBoundaries() {
        val spring = LocalDate.of(2026, 3, 29)
        val before = spring.minusDays(1).atTime(23, 30).atZone(berlin).toInstant().toEpochMilli()
        val closing = spring.atStartOfDay(berlin).toInstant().toEpochMilli()
        val afterJump = spring.atTime(3, 30).atZone(berlin).toInstant().toEpochMilli()
        val totals = DailyCounterAggregation.totals(
            listOf(
                DailyCounterAggregation.Sample(before, 6, 12.0),
                DailyCounterAggregation.Sample(closing, 6, 12.0),
                DailyCounterAggregation.Sample(afterJump, 6, 0.0),
                DailyCounterAggregation.Sample(afterJump, 0, -1.0),
                DailyCounterAggregation.Sample(afterJump, 0, Double.NaN),
            ),
            berlin,
            DailyCounterAggregation.Reset.LOCAL_MIDNIGHT,
        )
        assertEquals(12.0, totals.getValue(spring.minusDays(1)).total, 0.0)
        assertEquals(0.0, totals.getValue(spring).total, 0.0)
        assertTrue(totals.getValue(spring).monotonic)
        assertEquals(LocalDate.of(2026, 11, 27),
            DailyCounterAggregation.dayOf(Instant.parse("2026-11-28T00:00:00+01:00").toEpochMilli(), berlin))
    }
}

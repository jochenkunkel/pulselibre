package de.pulselibre

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

/** Welle 16D Q4: documents current day-counter/reset behavior without changing productive aggregation rules. */
class DailyCounterResetContractTest {
    private val zone = ZoneId.of("Europe/Berlin")

    private fun at(date: LocalDate, hour: Int, minute: Int = 0): Instant =
        date.atTime(hour, minute).atZone(zone).toInstant()

    @Test fun stepsUseHighestCumulativeValuePerLocalDayAndResetDoesNotLowerRecordedDay() {
        val day = LocalDate.of(2026, 12, 25)
        val previous = LocalDate.of(2026, 12, 24)
        val rows = listOf(
            at(previous, 12) to 3000.0,
            at(day, 8) to 8000.0,
            // A mid-day reset (new count 200) is currently still dominated by max() — documented, not changed.
            at(day, 12) to 200.0,
            at(day, 13) to 500.0,
            // Delayed prior-day reading timestamp stays on its local day, never folded into today.
            at(previous, 23, 59) to 4500.0,
        )
        val grouped = DailyAggregation.group(rows, zone, steps = true)
        assertEquals(8000.0, grouped[day]!!, 0.0)
        assertEquals(4500.0, grouped[previous]!!, 0.0)

        val outOfOrder = listOf(
            at(day, 12) to 200.0,
            at(day, 8) to 8000.0,
            at(day, 13) to 500.0,
        )
        assertEquals(8000.0, DailyAggregation.group(outOfOrder, zone, steps = true)[day]!!, 0.0)
    }

    @Test fun fallingCounterOnNewDayStaysSeparateAndFallingSameDayRemainsVisibleAsLowerTail() {
        val day1 = LocalDate.of(2026, 12, 24)
        val day2 = LocalDate.of(2026, 12, 25)
        val grouped = DailyAggregation.group(
            listOf(
                at(day1, 23) to 8000.0,
                at(day2, 0) to 200.0,
                at(day2, 1) to 150.0,
            ),
            zone,
            steps = true,
        )
        assertEquals(8000.0, grouped[day1]!!, 0.0)
        // Current rule treats even a falling same-day reading as day maximum; owner decision needed for reset epochs.
        assertEquals(200.0, grouped[day2]!!, 0.0)
    }

    @Test fun restingPulseRepeatedValuesUseMedianPerDayAndDeduplicateExactRepeats() {
        val day = LocalDate.of(2026, 12, 25)
        val rows = listOf(
            at(day, 7) to 54.0,
            at(day, 7) to 54.0,
            at(day, 8) to 56.0,
            at(day, 9) to 58.0,
        )
        assertEquals(56.0, DailyAggregation.group(rows, zone, steps = false)[day]!!, 0.0)
    }
}

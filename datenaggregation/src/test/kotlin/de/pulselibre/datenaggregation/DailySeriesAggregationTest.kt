package de.pulselibre.datenaggregation

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DailySeriesAggregationTest {
    private val berlin = ZoneId.of("Europe/Berlin")

    @Test fun medianAndCounterMaxUseLocalCalendarDaysAcrossDstAndKeepMissingDaysAbsent() {
        val springLate = Instant.parse("2026-03-29T21:59:00Z") // 23:59 CEST on 29 March
        val autumnLate = Instant.parse("2026-10-25T22:59:00Z") // 23:59 CET on 25 October
        val samples = listOf(
            DailySeriesAggregation.Sample(springLate, 60.0),
            DailySeriesAggregation.Sample(springLate, 64.0),
            DailySeriesAggregation.Sample(springLate, 62.0),
            DailySeriesAggregation.Sample(autumnLate, 58.0),
        )
        val medians = DailySeriesAggregation.group(samples, berlin, DailySeriesAggregation.Rule.GAUGE_MEDIAN)
        assertEquals(setOf(LocalDate.of(2026, 3, 29), LocalDate.of(2026, 10, 25)), medians.keys)
        assertEquals(62.0, medians.getValue(LocalDate.of(2026, 3, 29)), 0.0)
        assertEquals(58.0, medians.getValue(LocalDate.of(2026, 10, 25)), 0.0)
        assertFalse("missing day must not be zero-filled", medians.containsKey(LocalDate.of(2026, 3, 28)))
    }

    @Test fun exactRepeatsCountOnceButSameTimeDifferentValueRemains() {
        val at = Instant.parse("2026-12-25T08:00:00Z")
        val repeated = listOf(
            DailySeriesAggregation.Sample(at, 54.0),
            DailySeriesAggregation.Sample(at, 54.0),
            DailySeriesAggregation.Sample(at, 54.0),
            DailySeriesAggregation.Sample(at.plusSeconds(60), 58.0),
        )
        assertEquals(56.0, DailySeriesAggregation.group(repeated, ZoneId.of("UTC"), DailySeriesAggregation.Rule.GAUGE_MEDIAN)
            .getValue(LocalDate.of(2026, 12, 25)), 0.0)
        val different = listOf(DailySeriesAggregation.Sample(at, 50.0), DailySeriesAggregation.Sample(at, 60.0))
        assertEquals(55.0, DailySeriesAggregation.group(different, ZoneId.of("UTC"), DailySeriesAggregation.Rule.GAUGE_MEDIAN)
            .getValue(LocalDate.of(2026, 12, 25)), 0.0)
    }

    @Test fun counterMaxIsOrderIndependentAndNonFiniteValuesDoNotBecomeDayValues() {
        val day = LocalDate.of(2026, 12, 25)
        fun at(hour: Int) = day.atTime(hour, 0).atZone(berlin).toInstant()
        val samples = listOf(
            DailySeriesAggregation.Sample(at(12), 200.0),
            DailySeriesAggregation.Sample(at(8), 8000.0),
            DailySeriesAggregation.Sample(at(13), 500.0),
            DailySeriesAggregation.Sample(at(14), Double.NaN),
        )
        val grouped = DailySeriesAggregation.group(samples, berlin, DailySeriesAggregation.Rule.CUMULATIVE_COUNTER_MAX)
        assertEquals(8000.0, grouped.getValue(day), 0.0)
        assertEquals(1, grouped.size)
        assertEquals(emptyMap<LocalDate, Double>(),
            DailySeriesAggregation.group(listOf(DailySeriesAggregation.Sample(at(1), Double.POSITIVE_INFINITY)),
                berlin, DailySeriesAggregation.Rule.GAUGE_MEDIAN))
    }
}

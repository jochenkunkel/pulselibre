package de.pulselibre

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class DailyAggregationTest {
    private val berlin = java.time.ZoneId.of("Europe/Berlin")
    @Test fun groupsByLocalDayNotUtcDay() {
        val rows = listOf(
            java.time.Instant.parse("2026-11-17T23:30:00Z") to 60.0, // 00:30 Berlin on the 18th
            java.time.Instant.parse("2026-11-18T10:00:00Z") to 64.0
        )
        val g = DailyAggregation.group(rows, berlin, steps = false)
        assertEquals(1, g.size); assertEquals(62.0, g[LocalDate.of(2026, 11, 18)]!!, 1e-9)
    }
    @Test fun stepsUseHighestCounterOfTheDay() {
        val rows = listOf(java.time.Instant.parse("2026-11-18T08:00:00Z") to 1000.0,
            java.time.Instant.parse("2026-11-18T18:00:00Z") to 7000.0)
        assertEquals(7000.0, DailyAggregation.group(rows, berlin, steps = true).values.single(), 0.0)
    }
    @Test fun exactRepeatsOfOneReadingCountOnce() {
        val t = java.time.Instant.parse("2026-11-18T08:00:00Z")
        val rows = listOf(t to 50.0, t to 50.0, t to 50.0, t.plusSeconds(60) to 70.0, t.plusSeconds(120) to 72.0)
        // Without de-duplication the median would be 50; the three distinct readings give 70.
        assertEquals(70.0, DailyAggregation.group(rows, berlin, steps = false).values.single(), 0.0)
        // Same time, different value is no repeat: both stay.
        assertEquals(55.0, DailyAggregation.group(listOf(t to 50.0, t to 60.0), berlin, steps = false).values.single(), 0.0)
    }
    @Test fun daylightSavingDaysKeepTheirLocalBoundaries() {
        // 29.03.2026 has 23 h, 25.10.2026 has 25 h in Berlin: values just before local midnight stay on their day.
        val springLate = java.time.Instant.parse("2026-03-29T21:59:00Z") // 23:59 CEST
        val autumnLate = java.time.Instant.parse("2026-10-25T22:59:00Z") // 23:59 CET
        val g = DailyAggregation.group(listOf(springLate to 60.0, autumnLate to 62.0), berlin, steps = false)
        assertEquals(60.0, g[LocalDate.of(2026, 3, 29)]!!, 0.0)
        assertEquals(62.0, g[LocalDate.of(2026, 10, 25)]!!, 0.0)
        assertEquals(2, g.size)
    }


    @Test fun nonFiniteValuesAreIgnoredAndMissingDaysRemainMissing() {
        val day = java.time.Instant.parse("2026-12-25T08:00:00Z")
        val grouped = DailyAggregation.group(
            listOf(day to 54.0, day.plusSeconds(60) to Double.NaN, day.plusSeconds(120) to 58.0),
            java.time.ZoneId.of("UTC"), steps = false,
        )
        assertEquals(56.0, grouped.getValue(LocalDate.of(2026, 12, 25)), 0.0)
        assertEquals(1, grouped.size)
        assertFalse(grouped.containsKey(LocalDate.of(2026, 12, 24)))
    }

    @Test fun dailyValueReaderUsesTypedCompleteLocalDayWindowAndExistingCounterRule() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        val firstDay = LocalDate.of(2026, 11, 18)
        val today = LocalDate.of(2026, 11, 19)
        var askedMetric: DashboardMeasurement? = null
        var askedStart: java.time.Instant? = null
        var askedEnd: java.time.Instant? = null
        val port = DailyValueReadPort { metric, start, end ->
            askedMetric = metric
            askedStart = start
            askedEnd = end
            listOf(start.plusSeconds(3600) to 1000.0, end.minusSeconds(3600) to 7000.0)
        }

        val result = DailyValueReader(port).read(DashboardMeasurement.STEPS, firstDay, today, zone)

        assertEquals(DashboardMeasurement.STEPS, askedMetric)
        assertEquals(firstDay.atStartOfDay(zone).toInstant(), askedStart)
        assertEquals(today.atStartOfDay(zone).toInstant(), askedEnd)
        assertEquals(7000.0, result[firstDay]!!, 0.0)
    }
}

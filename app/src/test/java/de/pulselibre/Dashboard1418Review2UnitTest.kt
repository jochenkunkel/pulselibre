package de.pulselibre

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

/** Independent second-review probes for #1418 on c8d5d4a0 (synthetic data; additive review tests). */
class Dashboard1418Review2UnitTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026, 12, 29)

    @Test
    fun b6DistinctEqualValueLiveAndFitUnderFiveMinutesMustNotBeDroppedWithoutSharedIdentity() {
        val t = day.atTime(10, 0).atZone(berlin).toInstant()
        val live = listOf(t to 70.0, t.plusSeconds(600) to 80.0)
        // A real FIT band measurement that happens to have the same value 3 minutes later. Live events and FIT
        // observations share no sample/record identity or clock mapping; equal value + <5 min + unique pair is not proof
        // that both are the same physical measurement. Distinct genuine measurements must stay two values.
        val fitDistinct = listOf(t.plusSeconds(180) to 70.0)
        val merged = DashboardPeriodReader.mergeLiveAndFit(DashboardMeasurement.PULSE, berlin, live, fitDistinct)
        assertEquals("both genuine measurements must remain: live 70/80 + FIT 70 -> 3 values", 3, merged.size)
        val summary = DashboardDailyValues.summarizeDetailed(merged, DashboardMeasurement.PULSE, berlin, day, day.plusDays(1))
        assertEquals("accepted measurements for the day", 3, summary.sampleCounts[day])
        assertEquals("(70 + 70 + 80) / 3", 73.3333333333, summary.values[day]!!, 1e-6)
    }
}

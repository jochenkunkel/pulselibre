package de.pulselibre

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class TrendCardDataLoaderTest {
    @Test fun oneReadRequestPreservesCompleteDayAndBandWeekWindowsAndDomainResults() {
        val today = LocalDate.of(2026, 11, 18)
        val zone = ZoneId.of("Europe/Berlin")
        val rows = (1L..14L).flatMap { offset ->
            val time = today.minusDays(offset).atTime(12, 0).atZone(zone).toInstant()
            listOf(time to 60.0, time to 1_000.0 + offset * 100.0)
        }
        var calls = 0
        var captured: TrendCardReadRequest? = null
        val port = TrendCardReadPort { request ->
            calls++
            captured = request
            TrendCardReadResult(
                restingPulseRows = rows.filter { it.second == 60.0 },
                stepsRows = rows.filter { it.second >= 1_000.0 },
                stepsWithTodayRows = rows.filter { it.second >= 1_000.0 } +
                    (today.atTime(12, 0).atZone(zone).toInstant() to 2_500.0),
                stressRows = listOf(today.minusDays(1).atTime(10, 0).atZone(zone).toInstant().toEpochMilli() to 45.0),
                activeCalories = listOf(MonitoringDailyTotals.Sample(
                    today.minusDays(1).atTime(23, 59).atZone(zone).toInstant().toEpochMilli(), 1, 200.0
                )),
                moderateMinutes = listOf(today.minusDays(1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli() to 10.0),
                vigorousMinutes = listOf(today.minusDays(1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli() to 5.0)
            )
        }

        val data = TrendCardDataLoader(port).load(today, zone)

        assertEquals(1, calls)
        val request = requireNotNull(captured)
        assertEquals(today.minusDays(180).atStartOfDay(zone).toInstant(), request.historyStart)
        assertEquals(today.atStartOfDay(zone).toInstant(), request.completeDaysEnd)
        assertEquals(today.plusDays(1).atStartOfDay(zone).toInstant(), request.stepsWithTodayEnd)
        assertEquals(today.minusDays(WeekSummary.DAYS.toLong()).atStartOfDay(zone).toInstant().toEpochMilli(), request.bandWeekStartMs)
        assertEquals(today.atStartOfDay(zone).toInstant().toEpochMilli(), request.bandWeekEndMs)
        assertEquals(60.0, data.restDaily[today.minusDays(1)]!!, 0.0)
        assertEquals(1_100.0, data.stepsDaily[today.minusDays(1)]!!, 0.0)
        assertEquals(2_500.0, data.stepsWithToday[today]!!, 0.0)
        assertEquals(45.0, data.stressDaily[today.minusDays(1)]!!, 0.0)
        assertEquals(200.0, data.activeKcalDaily[today.minusDays(1)]!!, 0.0)
        assertEquals(20.0, data.intensityDaily[today.minusDays(1)]!!, 0.0)
        assertNotNull(data.overview)
    }
}

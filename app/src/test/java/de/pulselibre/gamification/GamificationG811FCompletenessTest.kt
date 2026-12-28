package de.pulselibre.gamification

import de.pulselibre.MonitoringDailyTotals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** G8.11-F1: conflicting cumulative/midnight evidence never becomes a completed day, in either input order. */
class GamificationG811FCompletenessTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026, 12, 26)
    private val today = day.plusDays(1)

    private fun ms(date: LocalDate, hour: Int, minute: Int = 0): Long =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun sample(date: LocalDate, hour: Int, value: Double, type: Int = 0): MonitoringDailyTotals.Sample =
        MonitoringDailyTotals.Sample(ms(date, hour), type, value)

    @Test
    fun conflictingCalorieValuesAtSameTimestampAndTypeStayUnknownInBothOrders() {
        val start = sample(day, 0, 10.0)
        val first = sample(day, 9, 300.0)
        val second = sample(day, 9, 400.0)
        val close = sample(today, 0, 500.0)
        for (samples in listOf(listOf(start, first, second, close), listOf(start, second, first, close))) {
            val result = DatabaseGamificationReadPort.activeCaloriesByDay(
                samples, day, day, today, zone,
            ).getValue(day)
            assertNull(result.value)
            assertEquals(DayCompleteness.UNKNOWN, result.completeness)
        }
    }

    @Test
    fun identicalCalorieDuplicatesKeepTheirLegitimateValue() {
        val samples = listOf(
            sample(day, 0, 10.0),
            sample(day, 9, 300.0),
            sample(day, 9, 300.0),
            sample(today, 0, 500.0),
        )
        val result = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples, day, day, today, zone,
        ).getValue(day)
        assertEquals(500.0, result.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, result.completeness)
    }

    @Test
    fun historicalCalorieDayWithClosingRecordButNoStartBoundaryIsUnknown() {
        val samples = listOf(
            sample(day, 9, 300.0),
            sample(today, 0, 500.0),
        )
        for (ordered in listOf(samples, samples.reversed())) {
            val result = DatabaseGamificationReadPort.activeCaloriesByDay(
                ordered, day, day, today, zone,
            ).getValue(day)
            assertNull(result.value)
            assertEquals(DayCompleteness.UNKNOWN, result.completeness)
        }
    }

    @Test
    fun conflictingModerateMidnightRecordCannotCloseTheDayAsComplete() {
        val moderate = listOf(
            ms(day, 10) to 30.0,
            ms(today, 0) to 0.0,
            ms(today, 0) to 45.0,
        )
        val vigorous = listOf(ms(day, 11) to 20.0, ms(today, 0) to 0.0)
        for (ordered in listOf(moderate, moderate.reversed())) {
            val result = DatabaseGamificationReadPort.activeMinutesByDay(
                ordered, vigorous, day, day, today, zone,
            ).getValue(day)
            assertNull(result.value)
            assertEquals(DayCompleteness.UNKNOWN, result.completeness)
        }
    }

    @Test
    fun conflictingVigorousMidnightRecordCannotCloseTheDayAsComplete() {
        val moderate = listOf(ms(day, 10) to 30.0, ms(today, 0) to 0.0)
        val vigorous = listOf(
            ms(day, 11) to 20.0,
            ms(today, 0) to 0.0,
            ms(today, 0) to 15.0,
        )
        val result = DatabaseGamificationReadPort.activeMinutesByDay(
            moderate, vigorous, day, day, today, zone,
        ).getValue(day)
        assertNull(result.value)
        assertEquals(DayCompleteness.UNKNOWN, result.completeness)
    }

    @Test
    fun identicalMidnightDuplicatesStillCloseBothMinuteCounters() {
        val moderate = listOf(ms(day, 10) to 30.0, ms(today, 0) to 0.0, ms(today, 0) to 0.0)
        val vigorous = listOf(ms(day, 11) to 20.0, ms(today, 0) to 0.0)
        val result = DatabaseGamificationReadPort.activeMinutesByDay(
            moderate, vigorous, day, day, today, zone,
        ).getValue(day)
        assertEquals(50.0, result.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, result.completeness)
    }

    @Test
    fun differentDeviceAndChallengeZonesNeverCertifyCaloriesFromAnotherZonesReset() {
        val challengeZone = ZoneId.of("America/New_York")
        val deviceZone = ZoneId.of("Europe/Berlin")
        val start = day.atStartOfDay(challengeZone).toInstant().toEpochMilli()
        val mid = day.atTime(12, 0).atZone(challengeZone).toInstant().toEpochMilli()
        val close = today.atStartOfDay(challengeZone).toInstant().toEpochMilli()
        val samples = listOf(
            MonitoringDailyTotals.Sample(start, 0, 10.0),
            MonitoringDailyTotals.Sample(mid, 0, 300.0),
            MonitoringDailyTotals.Sample(close, 0, 500.0),
        )
        val crossZone = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples, day, day, today, challengeZone, deviceZone = deviceZone,
        ).getValue(day)
        assertNull(crossZone.value)
        assertEquals(DayCompleteness.UNKNOWN, crossZone.completeness)

        // Same samples are complete only when the challenge zone matches the device-local day boundary.
        val aligned = DatabaseGamificationReadPort.activeCaloriesByDay(
            samples, day, day, today, challengeZone, deviceZone = challengeZone,
        ).getValue(day)
        assertEquals(500.0, aligned.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, aligned.completeness)
    }

    @Test
    fun differentDeviceAndChallengeZonesNeverCertifyMinutesAsComplete() {
        val challengeZone = ZoneId.of("America/New_York")
        val deviceZone = ZoneId.of("Europe/Berlin")
        val modAt = day.atTime(10, 0).atZone(challengeZone).toInstant().toEpochMilli()
        val vigAt = day.atTime(11, 0).atZone(challengeZone).toInstant().toEpochMilli()
        val close = today.atStartOfDay(challengeZone).toInstant().toEpochMilli()
        val moderate = listOf(modAt to 30.0, close to 0.0)
        val vigorous = listOf(vigAt to 20.0, close to 0.0)
        val crossZone = DatabaseGamificationReadPort.activeMinutesByDay(
            moderate, vigorous, day, day, today, challengeZone, deviceZone = deviceZone,
        ).getValue(day)
        assertEquals(50.0, crossZone.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, crossZone.completeness)

        val aligned = DatabaseGamificationReadPort.activeMinutesByDay(
            moderate, vigorous, day, day, today, challengeZone, deviceZone = challengeZone,
        ).getValue(day)
        assertEquals(50.0, aligned.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, aligned.completeness)
    }
}

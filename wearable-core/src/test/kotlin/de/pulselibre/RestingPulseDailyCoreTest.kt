package de.pulselibre

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Pure resting-pulse day selection runs without Android, SQLite or app UI. */
class RestingPulseDailyCoreTest {
    private val day = RestingPulseDaily.DAY_MS
    private val hour = 3_600_000L
    private fun c(t: Long, v: Double, band: Boolean) = RestingPulseDaily.Candidate(t, v, band)

    @Test fun bandDayValueWinsOverLaterLiveValuesAndLiveDaysAreCounted() {
        val result = RestingPulseDaily.pick(listOf(
            c(1_000L, 55.0, true), c(5_000L, 60.0, false), c(9_000L, 61.0, false),
            c(day + 1_000L, 58.0, false), c(day + 5_000L, 62.0, false)
        ), 0)
        assertEquals(listOf(55.0, 62.0), result.picks.map { it.value })
        assertEquals(1, result.liveDays)
    }

    @Test fun nonFiniteCandidatesAreIgnored() {
        val result = RestingPulseDaily.pick(listOf(c(1_000L, Double.NaN, true), c(2_000L, 59.0, false)), 0)
        assertEquals(listOf(59.0), result.picks.map { it.value })
        assertEquals(1, result.liveDays)
        assertFalse("resting_heart_rate" in RestingPulseDaily.DAY_SOURCES)
        assertEquals(setOf("current_day_resting_heart_rate", "resting_bpm"), RestingPulseDaily.DAY_SOURCES)
    }

    @Test fun localTimezoneDeterminesDayBoundary() {
        val zone = ZoneId.of("Europe/Berlin")
        val result = RestingPulseDaily.pick(listOf(
            c(day - 5 * hour, 50.0, false), c(day - 4 * hour, 51.0, false)
        ), zone)
        assertEquals(1, result.picks.size)
    }
}

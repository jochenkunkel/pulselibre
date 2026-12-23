package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test

class RestingPulseDailyTest {
    private val day = RestingPulseDaily.DAY_MS
    private fun c(t: Long, v: Double, preferred: Boolean) = RestingPulseDaily.Candidate(t, v, preferred)

    @Test fun bandDailyValueWinsOverLaterLiveValues() {
        val r = RestingPulseDaily.pick(listOf(c(1000, 55.0, true), c(5000, 60.0, false), c(9000, 61.0, false)), 0)
        assertEquals(listOf(c(1000, 55.0, true)), r.picks)
        assertEquals(0, r.liveDays)
    }

    @Test fun dayWithoutBandValueKeepsLastLiveValueAndIsCounted() {
        val r = RestingPulseDaily.pick(listOf(c(100, 58.0, false), c(200, 59.0, false), c(day + 10, 52.0, true)), 0)
        assertEquals(listOf(c(200, 59.0, false), c(day + 10, 52.0, true)), r.picks)
        assertEquals(1, r.liveDays)
    }

    @Test fun localOffsetMovesTheDayBoundary() {
        val hour = 3_600_000L
        val r = RestingPulseDaily.pick(listOf(c(day - hour, 50.0, false), c(day - 2 * hour, 51.0, false)), 2 * hour)
        assertEquals(1, r.picks.size)
        val split = RestingPulseDaily.pick(listOf(c(day - hour, 50.0, false), c(day - 3 * hour, 51.0, false)), 2 * hour)
        assertEquals(2, split.picks.size)
    }

    @Test fun sevenDayAverageIsNeverADaySource() {
        // #1016: 211/0 resting_heart_rate is a 7-day average; only 211/1 and live values may become a day point.
        assertEquals(setOf("current_day_resting_heart_rate", "resting_bpm"), RestingPulseSources.DAY_SOURCES)
        assertEquals("resting_heart_rate", RestingPulseSources.SEVEN_DAY_METRIC)
        assertEquals(false, RestingPulseSources.SEVEN_DAY_METRIC in RestingPulseSources.DAY_SOURCES)
    }
}

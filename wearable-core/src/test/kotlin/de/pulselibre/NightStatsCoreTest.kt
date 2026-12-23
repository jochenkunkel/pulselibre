package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1016: synthetic series only. */
class NightStatsCoreTest {
    private val h = 3_600_000L
    private val start = 100 * h; private val end = 107 * h

    @Test fun averagesAndMinimaUseOnlyTheSleepWindow() {
        val s = NightStatsCore.compute(start, end,
            heartRate = listOf(start - 1 to 90.0, start to 50.0, start + h to 60.0, end to 99.0, start + 2 * h to 0.0),
            spo2 = listOf(start to 96.0, start + h to 90.0, start + 2 * h to 30.0),
            respiration = listOf(start to 14.0, start + h to 12.0),
            hrv = listOf(end + h to 41.0, end + 2 * h to 44.0, end + 4 * h to 99.0),
            skinTemp = listOf(end + h to -0.4))
        assertEquals(55.0, s.avgHeartRate!!, 1e-9)
        assertEquals(93.0, s.avgSpo2!!, 1e-9); assertEquals(90.0, s.minSpo2!!, 1e-9)
        assertEquals(13.0, s.avgRespiration!!, 1e-9); assertEquals(12.0, s.minRespiration!!, 1e-9)
        assertEquals(44.0, s.hrvLastNight!!, 1e-9)
        assertEquals(-0.4, s.skinTempDeviation!!, 1e-9)
    }

    @Test fun noDataGivesEmptyStats() {
        val s = NightStatsCore.compute(start, end, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        assertTrue(s.isEmpty); assertNull(s.avgHeartRate); assertNull(s.minSpo2)
    }
}

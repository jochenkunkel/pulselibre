package de.pulselibre

import de.pulselibre.activities.BandSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DayTimelineStripsReadPortTest {
    private val request = DayTimelineStripRequest(dayStartMs = 1_000L, dayEndMs = 2_000L)

    @Test fun helperReturnsSuccessfulPortSnapshot() {
        val expected = DayTimelineStripSnapshot(
            sleep = listOf(SleepStages.Segment(900L, 1_100L, SleepStages.LIGHT)),
            activities = listOf(BandSession(1_200L, 60.0))
        )
        val actual = readDayTimelineStrips(DayTimelineStripsReadPort { requested ->
            assertEquals(request, requested)
            expected
        }, request)
        assertEquals(expected, actual)
    }

    @Test fun helperFallsBackToEmptyStripsWhenPortFails() {
        val actual = readDayTimelineStrips(DayTimelineStripsReadPort { error("busy") }, request)
        assertTrue(actual.sleep.isEmpty())
        assertTrue(actual.activities.isEmpty())
    }
}

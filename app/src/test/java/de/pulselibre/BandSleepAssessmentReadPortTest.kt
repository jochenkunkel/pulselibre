package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BandSleepAssessmentReadPortTest {
    @Test fun helperReturnsPortNights() {
        val expected = listOf(BandSleepAssessment.Night(
            startMs = 1_000L, endMs = 2_000L, score = 85, quality = null, durationScore = null,
            deepScore = null, lightScore = null, remScore = null, awakeScore = null,
            awakenings = null, avgStress = 3.0, restlessMoments = 4
        ))
        val actual = readBandSleepAssessmentsOrEmpty(BandSleepAssessmentReadPort { expected })
        assertEquals(expected, actual)
    }

    @Test fun helperFallsBackToEmptyListWhenPortFails() {
        val actual = readBandSleepAssessmentsOrEmpty(BandSleepAssessmentReadPort { error("busy") })
        assertTrue(actual.isEmpty())
    }
}

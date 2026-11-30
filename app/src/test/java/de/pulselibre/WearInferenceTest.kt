package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearInferenceTest {
    private val now = 1_000_000_000L
    @Test fun countersWithoutPulseMeanProbablyNotWorn() {
        assertEquals(120L, WearInference.secondsWithoutPulse(true, now - 120_000, now - 20_000, now))
    }
    @Test fun freshPulseOrQuietLinkOrNoRecordingSayNothing() {
        assertNull(WearInference.secondsWithoutPulse(true, now - 10_000, now - 5_000, now))
        assertNull(WearInference.secondsWithoutPulse(true, now - 400_000, now - 300_000, now)) // link quiet
        assertNull(WearInference.secondsWithoutPulse(false, now - 120_000, now - 20_000, now))
        assertNull(WearInference.secondsWithoutPulse(true, null, now, now))
    }
}

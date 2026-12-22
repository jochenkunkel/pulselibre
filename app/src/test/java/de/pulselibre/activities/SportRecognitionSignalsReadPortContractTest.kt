package de.pulselibre.activities

import de.pulselibre.activities.recognition.SportRecognition
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SportRecognitionSignalsReadPortContractTest {
    private val request = SportRecognitionSignalsRequest(1_000L, 31_000L)
    private val signals = SportRecognitionSignals(
        heartRate = listOf(SportSignalPoint(1_000L, 120.0, "bpm")),
        speed = listOf(SportSignalPoint(2_000L, 2.5, "m/s")),
        steps = listOf(SportSignalPoint(1_000L, 100.0, "count"), SportSignalPoint(20_000L, 120.0, "count"))
    )

    @Test fun helperReturnsPortSignalsAndPassesRequest() {
        val actual = readSportRecognitionSignalsOrNull(SportRecognitionSignalsReadPort { requested ->
            assertEquals(request, requested)
            signals
        }, request)
        assertSame(signals, actual)
    }

    @Test fun helperReturnsNullWhenPortFails() {
        assertNull(readSportRecognitionSignalsOrNull(SportRecognitionSignalsReadPort { error("busy") }, request))
    }

    @Test fun vectorDelegatesWindowToPortAndBuildsVectorFromSignals() {
        var captured: SportRecognitionSignalsRequest? = null
        val vector = SportRecognizer.vector(1_000L, 31_000L, emptyList(), SportRecognitionSignalsReadPort { requested ->
            captured = requested
            signals
        })
        assertEquals(request, captured)
        assertNotNull(vector)
    }

    @Test fun vectorProducesExactNumericFeaturesFromTypedSignals() {
        val signals = SportRecognitionSignals(
            heartRate = listOf(SportSignalPoint(1_000L, 100.0, "bpm"), SportSignalPoint(2_000L, 120.0, "bpm")),
            speed = listOf(SportSignalPoint(1_000L, 2.0, "m/s"), SportSignalPoint(20_000L, 4.0, "m/s")),
            steps = emptyList()
        )
        val vector = SportRecognizer.vector(0L, 60_000L, emptyList(), SportRecognitionSignalsReadPort { signals })
        assertNotNull(vector)
        vector!!

        fun assertFeature(feature: SportRecognition.Feature, expected: Double, reliability: Double) {
            val actual = vector.get(feature)
            assertNotNull("missing feature $feature", actual)
            assertEquals("feature value $feature", expected, actual!!, 1e-9)
            assertEquals("feature reliability $feature", reliability, vector.reliability(feature), 1e-9)
        }

        assertFeature(SportRecognition.Feature.LOG_DURATION, ln(2.0), 1.0)
        assertFeature(SportRecognition.Feature.HR_IQR, 0.0, 0.5)
        assertFeature(SportRecognition.Feature.SPEED_MEDIAN, 3.0, 0.5)
        assertFeature(SportRecognition.Feature.SPEED_P90, 3.0, 0.5)
        assertFeature(SportRecognition.Feature.SPEED_IQR, 0.0, 0.5)
        assertFeature(SportRecognition.Feature.MOVING_FRACTION, 1.0, 0.5)
        assertFeature(SportRecognition.Feature.STOP_RATE, 0.0, 0.5)
        assertNull("missing resting HR must not invent HR_ABOVE_REST", vector.get(SportRecognition.Feature.HR_ABOVE_REST))
        assertNull("no steps must not invent STEP_RATE", vector.get(SportRecognition.Feature.STEP_RATE))
    }

    @Test fun vectorSkipsPortForEmptyWindow() {
        var calls = 0
        val vector = SportRecognizer.vector(1_000L, 1_000L, emptyList(), SportRecognitionSignalsReadPort {
            calls++
            signals
        })
        assertNull(vector)
        assertEquals(0, calls)
    }
}

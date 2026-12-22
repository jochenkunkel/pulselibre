package de.pulselibre.activities

import de.pulselibre.ProjectionPoint

import de.pulselibre.activities.recognition.SportRecognition
import de.pulselibre.positiontracking.PositionPoint
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SportRecognitionSignalsReadPortContractTest {
    private val request = SportRecognitionSignalsRequest(1_000L, 31_000L)
    private val signals = SportRecognitionSignals(
        heartRate = listOf(ProjectionPoint(1_000L, 120.0, "bpm")),
        speed = listOf(ProjectionPoint(2_000L, 2.5, "m/s")),
        steps = listOf(ProjectionPoint(1_000L, 100.0, "count"), ProjectionPoint(20_000L, 120.0, "count"))
    )

    private fun assertFeature(
        vector: SportRecognition.Vector,
        feature: SportRecognition.Feature,
        expected: Double,
        reliability: Double,
        tolerance: Double = 1e-9
    ) {
        val actual = vector.get(feature)
        assertNotNull("missing feature $feature", actual)
        assertEquals("feature value $feature", expected, actual!!, tolerance)
        assertEquals("feature reliability $feature", reliability, vector.reliability(feature), 1e-9)
    }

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
            heartRate = listOf(ProjectionPoint(1_000L, 100.0, "bpm"), ProjectionPoint(2_000L, 120.0, "bpm")),
            speed = listOf(ProjectionPoint(1_000L, 2.0, "m/s"), ProjectionPoint(20_000L, 4.0, "m/s")),
            steps = emptyList()
        )
        val vector = SportRecognizer.vector(0L, 60_000L, emptyList(), SportRecognitionSignalsReadPort { signals })
        assertNotNull(vector)
        vector!!

        assertFeature(vector, SportRecognition.Feature.LOG_DURATION, ln(2.0), 1.0)
        assertFeature(vector, SportRecognition.Feature.HR_IQR, 0.0, 0.5)
        assertFeature(vector, SportRecognition.Feature.SPEED_MEDIAN, 3.0, 0.5)
        assertFeature(vector, SportRecognition.Feature.SPEED_P90, 3.0, 0.5)
        assertFeature(vector, SportRecognition.Feature.SPEED_IQR, 0.0, 0.5)
        assertFeature(vector, SportRecognition.Feature.MOVING_FRACTION, 1.0, 0.5)
        assertFeature(vector, SportRecognition.Feature.STOP_RATE, 0.0, 0.5)
        assertNull("missing resting HR must not invent HR_ABOVE_REST", vector.get(SportRecognition.Feature.HR_ABOVE_REST))
        assertNull("no steps must not invent STEP_RATE", vector.get(SportRecognition.Feature.STEP_RATE))
    }

    @Test fun stepCounterResetStartsANewEpochInsteadOfInventingOrDroppingSteps() {
        val signals = SportRecognitionSignals(
            heartRate = emptyList(),
            speed = emptyList(),
            steps = listOf(
                ProjectionPoint(0L, 100.0, "steps"),
                ProjectionPoint(10_000L, 110.0, "steps"),
                ProjectionPoint(20_000L, 120.0, "steps"),
                ProjectionPoint(30_000L, 125.0, "steps"),
                ProjectionPoint(40_000L, 5.0, "steps"), // reset: no negative delta, new epoch
                ProjectionPoint(50_000L, 20.0, "steps"),
                ProjectionPoint(60_000L, 35.0, "steps"),
                ProjectionPoint(70_000L, 50.0, "steps"),
                ProjectionPoint(80_000L, 65.0, "steps"),
                ProjectionPoint(90_000L, 80.0, "steps"),
                ProjectionPoint(100_000L, 95.0, "steps"),
                ProjectionPoint(110_000L, 110.0, "steps"),
                ProjectionPoint(120_000L, 125.0, "steps")
            )
        )
        val vector = SportRecognizer.vector(0L, 120_000L, emptyList(), SportRecognitionSignalsReadPort { signals })
        assertNotNull(vector)
        vector!!

        // Four 30 s windows: 10+10+5=25, 15+15=30, 15+15+15=45, 15+15+15=45 (the reset adds no increment).
        assertFeature(vector, SportRecognition.Feature.LOG_DURATION, ln(3.0), 1.0)
        assertFeature(vector, SportRecognition.Feature.STEP_RATE, 72.5, 1.0)
        assertFeature(vector, SportRecognition.Feature.STEP_RATE_P10, 50.0, 1.0)
        assertFeature(vector, SportRecognition.Feature.STEP_RATE_P90, 90.0, 1.0)
        assertFeature(vector, SportRecognition.Feature.STEP_RATE_IQR, 40.0, 1.0)
        assertFeature(vector, SportRecognition.Feature.STEP_ACTIVE_FRACTION, 1.0, 1.0)
        assertFeature(vector, SportRecognition.Feature.STEP_ZERO_FRACTION, 0.0, 1.0)
        assertFeature(vector, SportRecognition.Feature.STEP_HIGH_RATE_FRACTION, 0.0, 1.0)
        assertFeature(vector, SportRecognition.Feature.STEP_RATE_CV, 0.246256152708, 1.0)
        assertFeature(vector, SportRecognition.Feature.STEP_STARTS_PER_MIN, 0.0, 0.75)
        assertFeature(vector, SportRecognition.Feature.STEP_HIGH_STARTS_PER_MIN, 0.0, 0.75)
        assertFeature(vector, SportRecognition.Feature.STEP_ADJACENT_RATE_CHANGE, 1200.0 / 90.0, 0.75)
        listOf(50.0, 50.0, 60.0, 60.0, 90.0, 90.0, 90.0, 90.0).forEachIndexed { i, expected ->
            assertFeature(vector, SportRecognition.Feature.valueOf("STEP_BIN_$i"), expected, 1.0)
        }
        assertFeature(vector, SportRecognition.Feature.STEP_RATE_CHANGE, 40.0 / 7.0, 1.0)
        assertNull("fine step bins cannot be covered by 30 s windows", vector.get(SportRecognition.Feature.valueOf("STEP_FINE_0")))
        assertNull("no heart rate must stay missing", vector.get(SportRecognition.Feature.HR_IQR))
        assertNull("no speed must stay missing", vector.get(SportRecognition.Feature.SPEED_MEDIAN))
    }

    @Test fun missingSignalsProduceOnlyDurationAndNeverInventFeatures() {
        val empty = SportRecognitionSignals(emptyList(), emptyList(), emptyList())
        val vector = SportRecognizer.vector(0L, 60_000L, emptyList(), SportRecognitionSignalsReadPort { empty })
        assertNotNull(vector)
        vector!!

        assertFeature(vector, SportRecognition.Feature.LOG_DURATION, ln(2.0), 1.0)
        val present = SportRecognition.Feature.values().filter { vector.get(it) != null }.toSet()
        assertEquals(setOf(SportRecognition.Feature.LOG_DURATION), present)
    }

    @Test fun multipleWindowsKeepExactBinsAndReliabilities() {
        val signals = SportRecognitionSignals(
            heartRate = listOf(
                ProjectionPoint(0L, 100.0, "bpm"),
                ProjectionPoint(30_000L, 110.0, "bpm"),
                ProjectionPoint(60_000L, 120.0, "bpm"),
                ProjectionPoint(90_000L, 130.0, "bpm")
            ),
            speed = emptyList(),
            steps = emptyList()
        )
        val vector = SportRecognizer.vector(0L, 120_000L, emptyList(), SportRecognitionSignalsReadPort { signals })
        assertNotNull(vector)
        vector!!

        assertFeature(vector, SportRecognition.Feature.LOG_DURATION, ln(3.0), 1.0)
        assertFeature(vector, SportRecognition.Feature.HR_IQR, 20.0, 1.0)
        val bins = listOf(100.0, 100.0, 110.0, 110.0, 120.0, 120.0, 130.0, 130.0)
        bins.forEachIndexed { i, expected ->
            assertFeature(vector, SportRecognition.Feature.valueOf("HR_BIN_$i"), expected, 1.0)
        }
        assertFeature(vector, SportRecognition.Feature.HR_CHANGE, 30.0 / 7.0, 1.0)
        assertNull("fine bins cannot be covered by 30 s windows", vector.get(SportRecognition.Feature.valueOf("HR_FINE_0")))
    }

    @Test fun gpsContextProducesExactPhoneFeaturesWithoutCarriedHint() {
        val earthRadius = 6_371_000.0
        val tenMetersInDegrees = 10.0 / earthRadius * 180.0 / Math.PI
        val fixes = (0..12).map { i ->
            PositionPoint(
                timeMs = i * 5_000L,
                latitude = 0.0,
                longitude = i * tenMetersInDegrees,
                accuracyMeters = 3f
            )
        }
        val empty = SportRecognitionSignals(emptyList(), emptyList(), emptyList())
        val vector = SportRecognizer.vector(0L, 60_000L, fixes, SportRecognitionSignalsReadPort { empty })
        assertNotNull(vector)
        vector!!

        assertFeature(vector, SportRecognition.Feature.LOG_DURATION, ln(2.0), 1.0)
        assertFeature(vector, SportRecognition.Feature.PHONE_STATIONARY_FRACTION, 0.0, 1.0, tolerance = 1e-6)
        assertFeature(vector, SportRecognition.Feature.PHONE_EXTENT_M, 100.0, 1.0, tolerance = 1e-5)
        assertFeature(vector, SportRecognition.Feature.PHONE_PATH_PER_MIN, 48.0, 1.0, tolerance = 1e-5)
        assertFeature(vector, SportRecognition.Feature.PHONE_PATH_EXTENT_RATIO, 0.48, 1.0, tolerance = 1e-6)
        assertFeature(vector, SportRecognition.Feature.PHONE_TURNS_PER_MIN, 0.0, 1.0)
        assertFeature(vector, SportRecognition.Feature.PHONE_BURSTS_PER_MIN, 0.0, 1.0)
        assertNull("unknown placement must not claim a carried hint", vector.get(SportRecognition.Feature.PHONE_CARRIED_HINT))
        assertNull("unknown placement must not claim a left-aside hint", vector.get(SportRecognition.Feature.PHONE_LEFT_HINT))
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

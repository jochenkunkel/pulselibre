package de.pulselibre.activities.recognition

import de.pulselibre.SyntheticHistoricalSportSignalsReadPort
import de.pulselibre.SyntheticSportSignalsReadPort
import de.pulselibre.SyntheticWearableData
import de.pulselibre.activities.SportRecognitionSignals
import de.pulselibre.activities.SportRecognitionSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Pure sport analysis runs without the Android app module, using the shared deterministic fixture. */
class SportSignalAnalyzerGoldenTest {
    private fun snapshot(vector: SportRecognition.Vector): Map<SportRecognition.Feature, Pair<Double?, Double>> =
        SportRecognition.Feature.values().associateWith { vector.get(it) to vector.reliability(it) }

    @Test fun analyzerProducesIdenticalExactFeaturesAcrossFixtureProviders() {
        val request = SyntheticWearableData.analysisSportRequest
        val direct = SportSignalAnalyzer.vector(
            request.startMs, request.endMs, emptyList(), SyntheticSportSignalsReadPort()
        )
        val historical = SportSignalAnalyzer.vector(
            request.startMs, request.endMs, emptyList(), SyntheticHistoricalSportSignalsReadPort()
        )
        assertNotNull(direct); assertNotNull(historical)
        assertEquals(snapshot(direct!!), snapshot(historical!!))
        assertEquals(30.0, direct.get(SportRecognition.Feature.STEP_RATE)!!, 1e-9)
        assertEquals(0.75, direct.reliability(SportRecognition.Feature.STEP_RATE), 1e-9)
        assertNotNull(direct.get(SportRecognition.Feature.HR_IQR))
        assertNotNull(direct.get(SportRecognition.Feature.SPEED_MEDIAN))
    }

    @Test fun emptySignalsKeepOnlyDurationAndMissingStaysMissing() {
        val vector = SportSignalAnalyzer.vector(
            0L, 60_000L, emptyList(), object : SportRecognitionSignalsReadPort {
                override fun read(request: SportRecognitionSignalsRequest) =
                    SportRecognitionSignals(emptyList(), emptyList(), emptyList())
            }
        )
        assertNotNull(vector)
        assertEquals(setOf(SportRecognition.Feature.LOG_DURATION),
            SportRecognition.Feature.values().filter { vector!!.get(it) != null }.toSet())
    }

    @Test fun invalidWindowsReturnNullWithoutConsultingPort() {
        var calls = 0
        val vector = SportSignalAnalyzer.vector(1_000L, 1_000L, emptyList(), object : SportRecognitionSignalsReadPort {
            override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals {
                calls++
                return SportRecognitionSignals(emptyList(), emptyList(), emptyList())
            }
        })
        assertEquals(null, vector)
        assertEquals(0, calls)
    }
}

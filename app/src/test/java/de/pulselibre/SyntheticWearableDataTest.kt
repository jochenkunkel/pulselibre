package de.pulselibre

import de.pulselibre.activities.SportRecognitionSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportRecognizer
import de.pulselibre.activities.recognition.SportRecognition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyntheticWearableDataTest {
    private fun snapshot(vector: SportRecognition.Vector): Map<SportRecognition.Feature, Pair<Double?, Double>> =
        SportRecognition.Feature.values().associateWith { vector.get(it) to vector.reliability(it) }

    @Test
    fun directAndHistoricalProvidersProduceIdenticalSportAnalysis() {
        val start = SyntheticWearableData.START_MS
        val end = start + SyntheticWearableData.DURATION_MS
        val fromProjectionProvider = SportRecognizer.vector(
            start, end, emptyList(), SyntheticSportSignalsReadPort()
        )
        val fromHistoricalProvider = SportRecognizer.vector(
            start, end, emptyList(), SyntheticHistoricalSportSignalsReadPort()
        )
        assertNotNull(fromProjectionProvider)
        assertNotNull(fromHistoricalProvider)
        fromProjectionProvider!!
        fromHistoricalProvider!!

        assertEquals(snapshot(fromProjectionProvider), snapshot(fromHistoricalProvider))
        assertNotNull(fromProjectionProvider.get(SportRecognition.Feature.STEP_RATE))
        assertEquals(100.0, fromProjectionProvider.get(SportRecognition.Feature.STEP_RATE)!!, 1e-9)
        assertEquals(1.0, fromProjectionProvider.reliability(SportRecognition.Feature.STEP_RATE), 1e-9)
        assertNotNull(fromProjectionProvider.get(SportRecognition.Feature.HR_IQR))
        assertNotNull(fromProjectionProvider.get(SportRecognition.Feature.SPEED_MEDIAN))
        // Repeated deterministic delivery is byte-for-byte stable.
        val repeated = SyntheticSportSignalsReadPort().read(SportRecognitionSignalsRequest(start, end))
        assertEquals(SyntheticWearableData.heartRate, repeated.heartRate)
        assertEquals(SyntheticWearableData.speed, repeated.speed)
        assertEquals(SyntheticWearableData.steps, repeated.steps)
    }

    @Test
    fun missingHeartRateGapStaysEmptyInsteadOfZeroFilled() {
        val start = SyntheticWearableData.START_MS
        val gap = SyntheticSportSignalsReadPort().read(
            SportRecognitionSignalsRequest(start + 50_000L, start + 60_000L)
        )
        assertTrue("heart rate gap must not invent rows", gap.heartRate.isEmpty())
        assertEquals(0.0, gap.speed.single().value, 0.0)
        assertEquals(200.0, gap.steps.single().value, 0.0)
        assertTrue(SyntheticWearableData.heartRate.none { it.measuredAtMs in start + 50_000L until start + 60_000L })
    }

    @Test
    fun sleepStagesMatchAcrossDirectAndPortProviders() {
        val direct = SleepStages.of(SyntheticWearableData.sleepStages)
        val port = SleepStageReadPort { request ->
            SyntheticWearableData.sleepStages.filter {
                it.measuredAtMs >= request.startInclusiveMs && it.measuredAtMs < request.endExclusiveMs
            }
        }
        val throughPort = SleepStages.read(
            port,
            now = SyntheticWearableData.START_MS + SyntheticWearableData.SLEEP_WINDOW_MS + 60_000L
        )
        assertEquals(direct.events, throughPort.events)
        val thirtyMinutes = 30 * 60_000L
        assertEquals(
            mapOf(1 to thirtyMinutes, 2 to thirtyMinutes, 3 to thirtyMinutes, 4 to thirtyMinutes),
            SleepStages.durationsMs(throughPort)
        )
        assertEquals(listOf(2, 3, 4, 1), SleepStages.segments(throughPort.events).map { it.code })
    }

    @Test
    fun unknownQualityAndMissingProvenanceRemainExplicit() {
        val unknownQuality = SyntheticWearableData.unknownQualityObservations[0]
        assertEquals(HistoricalObservationQuality.UNKNOWN, unknownQuality.qualityKind)
        assertEquals(HistoricalObservationSource.FIT, unknownQuality.source)
        assertEquals(HistoricalObservationTimeBasis.UNKNOWN, unknownQuality.timeBasis)
        assertEquals(70.0, unknownQuality.value, 0.0)

        val unattributed = SyntheticWearableData.unknownQualityObservations[1]
        assertNull(unattributed.provenance)
        assertEquals(HistoricalObservationSource.UNATTRIBUTED, unattributed.source)
        assertEquals(HistoricalObservationQuality.UNKNOWN, unattributed.qualityKind)
        assertEquals(HistoricalObservationTimeBasis.UNKNOWN, unattributed.timeBasis)
    }

    @Test
    fun multipleSourcesKeepTheirOwnProvenance() {
        val observations = SyntheticWearableData.multiSourceObservations
        assertEquals(
            setOf("a".repeat(64), "b".repeat(64)),
            observations.mapNotNull { it.sourceId }.toSet()
        )
        assertEquals(setOf("band-a", "band-b"), observations.map { it.deviceId }.toSet())
        assertEquals(listOf(60.0, 61.0), observations.map { it.value })
        assertEquals(2, observations.count { it.source == HistoricalObservationSource.FIT })
    }

    @Test
    fun emptySyntheticSignalsStayEmptyThroughEveryCanonicalContract() {
        val empty = object : SportRecognitionSignalsReadPort {
            override fun read(request: SportRecognitionSignalsRequest) = de.pulselibre.activities.SportRecognitionSignals(
                emptyList(), emptyList(), emptyList()
            )
        }
        val vector = SportRecognizer.vector(
            SyntheticWearableData.START_MS,
            SyntheticWearableData.START_MS + SyntheticWearableData.DURATION_MS,
            emptyList(),
            empty
        )
        assertNotNull(vector)
        vector!!
        assertEquals(setOf(SportRecognition.Feature.LOG_DURATION), SportRecognition.Feature.values().filter { vector.get(it) != null }.toSet())
    }
}

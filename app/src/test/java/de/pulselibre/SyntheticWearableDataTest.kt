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

    private fun point(start: Long, offsetMs: Long, value: Double, unit: String) =
        ProjectionPoint(start + offsetMs, value, unit)

    @Test
    fun directAndHistoricalProvidersMatchExactWindowBoundarySnapshots() {
        val start = SyntheticWearableData.START_MS
        val direct = SyntheticSportSignalsReadPort()
        val historical = SyntheticHistoricalSportSignalsReadPort()
        val request = SyntheticWearableData.primarySportRequest

        val expectedHeartRate = listOf(
            point(start, 0L, 100.0, "bpm"),
            point(start, 10_000L, 104.0, "bpm"),
            point(start, 20_000L, 108.0, "bpm"),
            point(start, 30_000L, 112.0, "bpm"),
            point(start, 40_000L, 116.0, "bpm"),
            point(start, 70_000L, 120.0, "bpm"),
            point(start, 80_000L, 124.0, "bpm"),
            point(start, 90_000L, 127.0, "bpm"),
            point(start, 90_000L, 128.0, "bpm"),
            point(start, 100_000L, 132.0, "bpm"),
            point(start, 110_000L, 136.0, "bpm")
        )
        val expectedSpeed = listOf(
            point(start, 0L, 2.0, "m/s"),
            point(start, 10_000L, 2.5, "m/s"),
            point(start, 20_000L, 2.5, "m/s"),
            point(start, 30_000L, 3.0, "m/s"),
            point(start, 40_000L, 3.0, "m/s"),
            point(start, 50_000L, 0.0, "m/s"),
            point(start, 60_000L, 2.5, "m/s"),
            point(start, 70_000L, 3.0, "m/s"),
            point(start, 80_000L, 3.0, "m/s"),
            point(start, 90_000L, 2.5, "m/s"),
            point(start, 100_000L, 2.0, "m/s"),
            point(start, 110_000L, 2.0, "m/s")
        )
        val expectedSteps = listOf(
            point(start, -60_000L, 85.0, "steps"),
            point(start, -10_000L, 100.0, "steps"),
            point(start, 0L, 110.0, "steps"),
            point(start, 10_000L, 120.0, "steps"),
            point(start, 20_000L, 130.0, "steps"),
            point(start, 30_000L, 140.0, "steps"),
            point(start, 40_000L, 150.0, "steps"),
            point(start, 50_000L, 160.0, "steps"),
            point(start, 60_000L, 5.0, "steps"),
            point(start, 70_000L, 15.0, "steps"),
            point(start, 80_000L, 25.0, "steps"),
            point(start, 90_000L, 35.0, "steps"),
            point(start, 100_000L, 45.0, "steps"),
            point(start, 110_000L, 55.0, "steps"),
            point(start, 120_000L, 65.0, "steps"),
            point(start, 130_000L, 75.0, "steps")
        )
        val expected = de.pulselibre.activities.SportRecognitionSignals(
            heartRate = expectedHeartRate,
            speed = expectedSpeed,
            steps = expectedSteps
        )

        assertEquals(expected, direct.read(request))
        assertEquals(expected, historical.read(request))
        // Exact boundaries / duplicates / same-unit noise are excluded by the shared fixture contract.
        assertTrue(expected.heartRate.none { it.measuredAtMs == start - 10_000L || it.measuredAtMs == start + 120_000L })
        assertTrue(expected.heartRate.none { it.value == 220.0 || it.value == 55.0 || it.value == 58.0 || it.value == 59.0 || it.value == 180.0 })
        assertTrue(expected.steps.none { it.value == 80.0 || it.value == 95.0 || it.value == 96.0 || it.value == 999.0 })
        assertTrue(expected.steps.any { it.measuredAtMs == start - 60_000L })
        assertTrue(expected.steps.any { it.measuredAtMs == start - 10_000L })
        assertTrue(expected.steps.any { it.measuredAtMs == start })
        assertTrue(expected.steps.any { it.measuredAtMs == start + 120_000L })
        assertTrue(expected.steps.any { it.measuredAtMs == start + 130_000L })
    }

    @Test
    fun syntheticProvenanceMatchesOriginAndNeverInventsFitForLiveOrImport() {
        val base = SyntheticWearableData.sportSamples.first {
            it.origin == MeasurementOrigin.BAND && it.metric == "heart_rate" && !it.duplicate
        }
        val bandSample = base.copy(receivedAtMs = base.measuredAtMs + 2_500L)
        val bandObservation = bandSample.toHistoricalObservation()
        assertEquals(HistoricalObservationSource.FIT, bandObservation.source)
        assertNotNull(bandObservation.provenance)
        assertEquals(64, bandObservation.provenance!!.sourceFileSha256.length)
        assertEquals(HistoricalObservationQuality.PROFILE_VALID, bandObservation.qualityKind)
        assertEquals(HistoricalObservationTimeBasis.FIT_DIRECT, bandObservation.timeBasis)
        assertEquals(ObservationMetadataAvailability.PROVEN, bandObservation.provenanceAvailability)
        assertEquals(ObservationMetadataAvailability.PROVEN, bandObservation.receivedAtAvailability)
        assertEquals(bandSample.measuredAtMs, bandObservation.measuredAt.toEpochMilli())
        assertEquals(bandSample.measuredAtMs + 2_500L, bandObservation.receivedAt!!.toEpochMilli())
        assertTrue(bandObservation.measuredAt != bandObservation.receivedAt)

        val liveBase = SyntheticWearableData.sportSamples.first {
            it.origin == MeasurementOrigin.LIVE && it.metric == "steps" && !it.duplicate
        }
        val liveSample = liveBase.copy(receivedAtMs = liveBase.measuredAtMs + 1_000L)
        val liveObservation = liveSample.toHistoricalObservation()
        assertEquals(HistoricalObservationSource.UNATTRIBUTED, liveObservation.source)
        assertNull(liveObservation.provenance)
        assertNull(liveObservation.sourceId)
        assertEquals(HistoricalObservationQuality.UNKNOWN, liveObservation.qualityKind)
        assertEquals(HistoricalObservationTimeBasis.UNKNOWN, liveObservation.timeBasis)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, liveObservation.provenanceAvailability)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, liveObservation.qualityAvailability)
        assertEquals(liveSample.measuredAtMs, liveObservation.measuredAt.toEpochMilli())
        assertEquals(liveSample.measuredAtMs + 1_000L, liveObservation.receivedAt!!.toEpochMilli())

        val importObservation = liveSample.copy(origin = MeasurementOrigin.IMPORT).toHistoricalObservation()
        assertNull("IMPORT must not claim FIT provenance", importObservation.provenance)
        assertEquals(HistoricalObservationSource.UNATTRIBUTED, importObservation.source)
        val noReceived = base.copy(receivedAtMs = null).toHistoricalObservation()
        assertNull(noReceived.receivedAt)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, noReceived.receivedAtAvailability)
    }

    @Test
    fun fallbackUsesOnlyLiveBpmAndNotRestingPulseOrLiveSpeed() {
        val start = SyntheticWearableData.FALLBACK_START_MS
        val request = SyntheticWearableData.fallbackSportRequest
        val expected = de.pulselibre.activities.SportRecognitionSignals(
            heartRate = listOf(
                ProjectionPoint(start, 65.0, "bpm"),
                ProjectionPoint(start + 10_000L, 66.0, "bpm")
            ),
            speed = emptyList(),
            steps = listOf(
                ProjectionPoint(start, 10.0, "steps"),
                ProjectionPoint(start + 10_000L, 15.0, "steps")
            )
        )
        assertEquals(expected, SyntheticSportSignalsReadPort().read(request))
        assertEquals(expected, SyntheticHistoricalSportSignalsReadPort().read(request))
    }

    @Test
    fun historicalProviderSelectsMetricIdentityAndSourceRatherThanUnit() {
        val onlyRestingBand = SyntheticWearableData.sportSamples
            .filter { it.origin == MeasurementOrigin.BAND && it.metric in setOf("resting_heart_rate", "current_day_resting_heart_rate") }
            .map { SyntheticHistoricalSignalRow(it.toHistoricalObservation(), it.duplicate) }
        val onlyRestingLive = SyntheticWearableData.sportSamples
            .filter { it.origin == MeasurementOrigin.LIVE && it.metric == "resting_bpm" }
        val provider = SyntheticHistoricalSportSignalsReadPort(onlyRestingBand, onlyRestingLive)

        val primary = provider.read(SyntheticWearableData.primarySportRequest)
        assertTrue("same-unit resting observations must not become heart rate", primary.heartRate.isEmpty())
        assertTrue(primary.speed.isEmpty())
        assertTrue(primary.steps.isEmpty())
        val fallback = provider.read(SyntheticWearableData.fallbackSportRequest)
        assertTrue(fallback.heartRate.isEmpty())
    }

    @Test
    fun missingHeartRateGapStaysEmptyInsteadOfZeroFilled() {
        val start = SyntheticWearableData.START_MS
        val direct = SyntheticSportSignalsReadPort().read(
            SportRecognitionSignalsRequest(start + 50_000L, start + 60_000L)
        )
        val historical = SyntheticHistoricalSportSignalsReadPort().read(
            SportRecognitionSignalsRequest(start + 50_000L, start + 60_000L)
        )
        assertEquals(direct, historical)
        assertTrue("heart rate gap must not invent rows", direct.heartRate.isEmpty())
        assertEquals(0.0, direct.speed.single().value, 0.0) // reported value, not a missing sentinel
        assertEquals(ProjectionPoint(start - 10_000L, 100.0, "steps"), direct.steps.first())
        assertEquals(ProjectionPoint(start + 110_000L, 55.0, "steps"), direct.steps.last())
        assertEquals(13, direct.steps.size)
    }

    @Test
    fun directHistoricalAndNumericAnalysisResultsStayIdentical() {
        val request = SyntheticWearableData.analysisSportRequest
        val directPort = SyntheticSportSignalsReadPort()
        val historicalPort = SyntheticHistoricalSportSignalsReadPort()
        assertEquals(directPort.read(request), historicalPort.read(request))

        val fromDirect = SportRecognizer.vector(request.startMs, request.endMs, emptyList(), directPort)
        val fromHistorical = SportRecognizer.vector(request.startMs, request.endMs, emptyList(), historicalPort)
        assertNotNull(fromDirect)
        assertNotNull(fromHistorical)
        fromDirect!!
        fromHistorical!!
        assertEquals(snapshot(fromDirect), snapshot(fromHistorical))
        assertNotNull(fromDirect.get(SportRecognition.Feature.STEP_RATE))
        assertEquals(45.0 * 60.0 / 90.0, fromDirect.get(SportRecognition.Feature.STEP_RATE)!!, 1e-9)
        assertEquals(0.75, fromDirect.reliability(SportRecognition.Feature.STEP_RATE), 1e-9)
        assertEquals(45.0 * 60.0 / 90.0, fromHistorical.get(SportRecognition.Feature.STEP_RATE)!!, 1e-9)
        assertNotNull(fromDirect.get(SportRecognition.Feature.HR_IQR))
        assertNotNull(fromDirect.get(SportRecognition.Feature.SPEED_MEDIAN))
    }

    @Test
    fun repeatedDeterministicDeliveryIsStable() {
        val request = SyntheticWearableData.primarySportRequest
        assertEquals(SyntheticSportSignalsReadPort().read(request), SyntheticSportSignalsReadPort().read(request))
        assertEquals(SyntheticHistoricalSportSignalsReadPort().read(request), SyntheticHistoricalSportSignalsReadPort().read(request))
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

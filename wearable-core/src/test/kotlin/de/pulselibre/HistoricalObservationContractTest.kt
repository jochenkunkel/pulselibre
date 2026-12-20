package de.pulselibre

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoricalObservationContractTest {
    @Test
    fun fitObservationExposesTypedProvenanceAndMeasurementSemantics() {
        val observation = observation(
            metric = "heart_rate",
            unit = "bpm",
            provenance = HistoricalObservation.Provenance(
                sourceFileSha256 = "a".repeat(64),
                recordOrdinal = 7,
                globalMessageNumber = 20,
                fieldNumber = 3,
                quality = "PROFILE_VALID",
                decoderVersion = "decoder-1",
                timestampOrigin = "RECONSTRUCTED_TS16"
            )
        )

        assertEquals(HistoricalObservationSource.FIT, observation.source)
        assertEquals("a".repeat(64), observation.sourceId)
        assertEquals(HistoricalObservationQuality.PROFILE_VALID, observation.qualityKind)
        assertEquals(HistoricalObservationTimeBasis.FIT_RECONSTRUCTED, observation.timeBasis)
        assertEquals(HistoricalObservationUnitKind.BEATS_PER_MINUTE, observation.unitKind)
        assertEquals(HistoricalObservationValueKind.GAUGE, observation.valueKind)
    }

    @Test
    fun unattributedAndUnknownValuesRemainExplicitlyUnknown() {
        val unattributed = observation(metric = "distance", unit = "furlongs", provenance = null)
        assertEquals(HistoricalObservationSource.UNATTRIBUTED, unattributed.source)
        assertEquals(null, unattributed.sourceId)
        assertEquals(HistoricalObservationQuality.UNKNOWN, unattributed.qualityKind)
        assertEquals(HistoricalObservationTimeBasis.UNKNOWN, unattributed.timeBasis)
        assertEquals(HistoricalObservationUnitKind.UNKNOWN, unattributed.unitKind)
        assertEquals(HistoricalObservationValueKind.UNKNOWN, unattributed.valueKind)

        val unknownFitMetric = observation(
            metric = "future_metric",
            unit = "device_scale",
            provenance = provenance(quality = "FUTURE_QUALITY", timestampOrigin = "FUTURE_ORIGIN")
        )
        assertEquals(HistoricalObservationQuality.UNKNOWN, unknownFitMetric.qualityKind)
        assertEquals(HistoricalObservationTimeBasis.UNKNOWN, unknownFitMetric.timeBasis)
        assertEquals(HistoricalObservationUnitKind.DEVICE_SCALE, unknownFitMetric.unitKind)
        assertEquals(HistoricalObservationValueKind.UNKNOWN, unknownFitMetric.valueKind)
    }

    @Test
    fun recognizedFitCountersAndReconstructionOriginsRemainDistinct() {
        val counter = observation(
            metric = "distance",
            unit = "m",
            provenance = provenance(timestampOrigin = "RECONSTRUCTED_COMPRESSED")
        )
        val direct = observation(
            metric = "distance",
            unit = "m",
            provenance = provenance(timestampOrigin = "DIRECT")
        )

        assertEquals(HistoricalObservationValueKind.COUNTER, counter.valueKind)
        assertEquals(HistoricalObservationUnitKind.METERS, counter.unitKind)
        assertEquals(HistoricalObservationTimeBasis.FIT_RECONSTRUCTED, counter.timeBasis)
        assertEquals(HistoricalObservationTimeBasis.FIT_DIRECT, direct.timeBasis)
    }

    private fun observation(
        metric: String,
        unit: String,
        provenance: HistoricalObservation.Provenance?
    ) = HistoricalObservation(
        deviceId = "device-under-test",
        metric = metric,
        measuredAt = Instant.parse("2026-12-20T12:00:00Z"),
        value = 72.0,
        unit = unit,
        sampleId = "sample-1",
        receivedAt = null,
        provenance = provenance
    )

    private fun provenance(
        quality: String = "PROFILE_VALID",
        timestampOrigin: String = "DIRECT"
    ) = HistoricalObservation.Provenance(
        sourceFileSha256 = "b".repeat(64),
        recordOrdinal = 1,
        globalMessageNumber = 1,
        fieldNumber = 1,
        quality = quality,
        decoderVersion = "decoder-1",
        timestampOrigin = timestampOrigin
    )
}

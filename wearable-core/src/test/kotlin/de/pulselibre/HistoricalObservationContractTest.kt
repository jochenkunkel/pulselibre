package de.pulselibre

import de.pulselibre.datenaggregation.MetricQuality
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

    @Test
    fun metadataAvailabilityDistinguishesProvenUnknownAndUnavailable() {
        val proven = observation(
            metric = "heart_rate",
            unit = "bpm",
            provenance = provenance(quality = "PROFILE_VALID", timestampOrigin = "DIRECT")
        ).copy(receivedAt = Instant.parse("2026-12-20T12:00:01Z"))
        assertEquals("heart_rate", proven.metricIdentity)
        assertEquals(ObservationMetadataAvailability.PROVEN, proven.metricIdentityAvailability)
        assertEquals(ObservationMetadataAvailability.PROVEN, proven.provenanceAvailability)
        assertEquals(ObservationMetadataAvailability.PROVEN, proven.qualityAvailability)
        assertEquals(ObservationMetadataAvailability.PROVEN, proven.timestampBasisAvailability)
        assertEquals(ObservationMetadataAvailability.PROVEN, proven.deviceIdAvailability)
        assertEquals(ObservationMetadataAvailability.PROVEN, proven.sampleIdAvailability)
        assertEquals("sample-1", proven.sampleIdOrNull)
        assertEquals(ObservationMetadataAvailability.PROVEN, proven.receivedAtAvailability)

        val unknown = observation(
            metric = "future_metric",
            unit = "device_scale",
            provenance = provenance(quality = "FUTURE_QUALITY", timestampOrigin = "FUTURE_ORIGIN")
        )
        assertEquals(null, unknown.metricIdentity)
        assertEquals(ObservationMetadataAvailability.UNKNOWN, unknown.metricIdentityAvailability)
        assertEquals(ObservationMetadataAvailability.PROVEN, unknown.provenanceAvailability)
        assertEquals(ObservationMetadataAvailability.UNKNOWN, unknown.qualityAvailability)
        assertEquals(ObservationMetadataAvailability.UNKNOWN, unknown.timestampBasisAvailability)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, unknown.receivedAtAvailability)

        val unavailable = observation(metric = "distance", unit = "m", provenance = null)
        assertEquals("distance", unavailable.metricIdentity)
        assertEquals(ObservationMetadataAvailability.PROVEN, unavailable.metricIdentityAvailability)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, unavailable.provenanceAvailability)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, unavailable.qualityAvailability)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, unavailable.timestampBasisAvailability)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, unavailable.receivedAtAvailability)

        val missingFields = observation(metric = " ", unit = "bpm", provenance = null)
            .copy(deviceId = "", sampleId = "")
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, missingFields.metricIdentityAvailability)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, missingFields.deviceIdAvailability)
        assertEquals(ObservationMetadataAvailability.UNAVAILABLE, missingFields.sampleIdAvailability)
        assertEquals(null, missingFields.sampleIdOrNull)

        // A catalog-level quality class must not be copied wholesale onto individual observations.
        assertEquals(MetricQuality.UNVERIFIED, de.pulselibre.datenaggregation.MetricCatalog.SPO2.quality)
        val spo2 = observation(
            metric = "spo2",
            unit = "percent",
            provenance = provenance(quality = "PROFILE_VALID", timestampOrigin = "DIRECT")
        )
        assertEquals(HistoricalObservationQuality.PROFILE_VALID, spo2.qualityKind)
        assertEquals(ObservationMetadataAvailability.PROVEN, spo2.qualityAvailability)
    }

    @Test
    fun snapshotStateNeverTreatsUnpinnedFinalPageAsConsistentSnapshot() {
        val row = observation(
            metric = "heart_rate",
            unit = "bpm",
            provenance = provenance(quality = "PROFILE_VALID", timestampOrigin = "DIRECT")
        )
        val cursor = HistoricalObservationQuery.Cursor(1_000L, "device-under-test", "heart_rate", "sample-1")
        val truncated = HistoricalObservationPage(listOf(row), cursor, snapshotVersion = null)
        assertEquals(true, truncated.isTruncated)
        assertEquals(false, truncated.hasPinnedSnapshot)
        assertEquals(HistoricalObservationSnapshotState.TRUNCATED, truncated.snapshotState)

        val finalUnpinned = HistoricalObservationPage(listOf(row), null, snapshotVersion = null)
        assertEquals(false, finalUnpinned.isTruncated)
        assertEquals(false, finalUnpinned.hasPinnedSnapshot)
        assertEquals(HistoricalObservationSnapshotState.FINAL_UNPINNED, finalUnpinned.snapshotState)

        val finalPinned = HistoricalObservationPage(listOf(row), null, snapshotVersion = 42L)
        assertEquals(true, finalPinned.hasPinnedSnapshot)
        assertEquals(HistoricalObservationSnapshotState.FINAL_PINNED, finalPinned.snapshotState)

        val unpinnedRead = HistoricalObservationReadResult(listOf(row), null)
        assertEquals(false, unpinnedRead.isPinnedConsistentSnapshot)
        assertEquals(HistoricalObservationSnapshotState.FINAL_UNPINNED, unpinnedRead.snapshotState)
        val pinnedRead = HistoricalObservationReadResult(listOf(row), 42L)
        assertEquals(true, pinnedRead.isPinnedConsistentSnapshot)
        assertEquals(HistoricalObservationSnapshotState.FINAL_PINNED, pinnedRead.snapshotState)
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

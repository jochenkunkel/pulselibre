package de.pulselibre

import de.pulselibre.fit.FitReviewCandidateProjector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FitReviewCandidateProjectorTest {
    @Test fun projectsKnownCandidateAndPreservesSourceAndTimestampMetadata() {
        val candidate = candidate("reading_spo2", 97.0, global = 269, field = 0)
        val projected = FitReviewCandidateProjector.project(listOf(candidate)).single()

        assertEquals(FitHistoricalObservations.Metric.SPO2, projected.metric)
        assertEquals("percent", projected.unit)
        assertEquals(97.0, projected.value, 0.0)
        assertEquals(candidate.timestampEpochMillis, projected.timestampEpochMillis)
        assertEquals(candidate.sourceFileSha256, projected.sourceFileSha256)
        assertEquals(candidate.idempotencyKey, projected.idempotencyKey)
        assertEquals(FitHistoricalObservations.Quality.PROFILE_VALID, projected.quality)
        assertEquals(candidate.timestampOrigin, projected.timestampOrigin)
    }

    @Test fun appliesCycleScalingAndStatusFilters() {
        val projected = FitReviewCandidateProjector.project(
            listOf(candidate("monitoring_cycles", 6.0), candidate("stress_level_value", 0.0))
        )

        assertEquals(1, projected.size)
        assertEquals(FitHistoricalObservations.Metric.MONITORING_CYCLES, projected.single().metric)
        assertEquals(3.0, projected.single().value, 0.0)
    }

    @Test fun rejectsOutOfRangeMeasurementsAndUnknownFields() {
        val projected = FitReviewCandidateProjector.project(
            listOf(
                candidate("reading_spo2", 101.0),
                candidate("respiration_rate", 0.0),
                candidate("hrv_value", 0.0),
                candidate("unmapped_profile_field", 12.0)
            )
        )

        assertEquals(emptyList<FitHistoricalObservations.Observation>(), projected)
    }

    @Test fun duplicateFingerprintTracksOnlyMetricTimeAndValue() {
        val first = FitReviewCandidateProjector.project(listOf(candidate("reading_spo2", 97.0))).single()
        val sameValue = FitReviewCandidateProjector.project(listOf(candidate("reading_spo2", 97.0))).single()
        val otherValue = FitReviewCandidateProjector.project(listOf(candidate("reading_spo2", 98.0))).single()

        assertEquals(first.duplicateFingerprint, sameValue.duplicateFingerprint)
        assertNotEquals(first.duplicateFingerprint, otherValue.duplicateFingerprint)
    }

    @Test fun missingTimestampKeepsCandidateButMarksObservationQuality() {
        val projected = FitReviewCandidateProjector.project(
            listOf(candidate("reading_spo2", 97.0, timestamp = null))
        ).single()

        assertNull(projected.timestampEpochMillis)
        assertEquals(FitHistoricalObservations.Quality.MISSING_TIMESTAMP, projected.quality)
    }

    private fun candidate(
        name: String,
        value: Double,
        global: Int = 55,
        field: Int = 3,
        timestamp: Long? = 1_700_000_000_000L
    ) = FitHistoricalObservations.ReviewCandidate(
        profileFieldName = name,
        value = value,
        unit = "profile_code",
        timestampEpochMillis = timestamp,
        sourceFileSha256 = "source",
        recordOrdinal = 1,
        globalMessageNumber = global,
        fieldNumber = field
    )
}

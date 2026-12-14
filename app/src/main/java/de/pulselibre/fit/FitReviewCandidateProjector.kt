package de.pulselibre.fit

import de.pulselibre.FitHistoricalObservations
import de.pulselibre.MonitoringActivityIntensity
import de.pulselibre.lowerHex
import java.security.MessageDigest

/** Promotes only explicitly accepted review-candidate values into FIT observations. */
internal object FitReviewCandidateProjector {
    fun project(candidates: List<FitHistoricalObservations.ReviewCandidate>): List<FitHistoricalObservations.Observation> =
        candidates.mapNotNull { candidate ->
            val metric = when (candidate.profileFieldName) {
                "stress_level_value" -> FitHistoricalObservations.Metric.STRESS
                "respiration_rate" -> FitHistoricalObservations.Metric.RESPIRATION
                "reading_spo2" -> FitHistoricalObservations.Metric.SPO2
                "reading_confidence" -> FitHistoricalObservations.Metric.SPO2_CONFIDENCE
                "spo2_measurement_mode" -> FitHistoricalObservations.Metric.SPO2_MEASUREMENT_MODE
                "sleep_level" -> FitHistoricalObservations.Metric.SLEEP_LEVEL
                "average_deviation" -> FitHistoricalObservations.Metric.SKIN_TEMPERATURE_DEVIATION
                "average_7_day_deviation" -> FitHistoricalObservations.Metric.SKIN_TEMPERATURE_7_DAY_DEVIATION
                "monitoring_cycles" -> FitHistoricalObservations.Metric.MONITORING_CYCLES
                "monitoring_activity_type" -> FitHistoricalObservations.Metric.MONITORING_ACTIVITY_TYPE
                MonitoringActivityIntensity.ACTIVITY_TYPE -> FitHistoricalObservations.Metric.MONITORING_CURRENT_ACTIVITY_TYPE
                MonitoringActivityIntensity.INTENSITY -> FitHistoricalObservations.Metric.MONITORING_INTENSITY_CODE
                else -> FitProfileFieldRegistry.profileScalarMetric(candidate.profileFieldName)
            } ?: return@mapNotNull null

            // Monitoring field 3 is a count of half cycles; no steps/strokes are derived.
            val value = if (metric == FitHistoricalObservations.Metric.MONITORING_CYCLES) {
                candidate.value / 2.0
            } else {
                candidate.value
            }
            if (isStatusOrInvalid(metric, value)) return@mapNotNull null

            val quality = if (candidate.timestampEpochMillis == null) {
                FitHistoricalObservations.Quality.MISSING_TIMESTAMP
            } else {
                FitHistoricalObservations.Quality.PROFILE_VALID
            }
            val semanticKey = "${metric.name}:${candidate.timestampEpochMillis ?: "missing"}:${value.toBits()}"
            FitHistoricalObservations.Observation(
                metric = metric,
                timestampEpochMillis = candidate.timestampEpochMillis,
                value = value,
                unit = metric.unit,
                sourceFileSha256 = candidate.sourceFileSha256,
                recordOrdinal = candidate.recordOrdinal,
                globalMessageNumber = candidate.globalMessageNumber,
                fieldNumber = candidate.fieldNumber,
                quality = quality,
                timestampOrigin = candidate.timestampOrigin,
                idempotencyKey = candidate.idempotencyKey,
                duplicateFingerprint = MessageDigest.getInstance("SHA-256")
                    .digest(semanticKey.toByteArray()).lowerHex()
            )
        }

    private fun isStatusOrInvalid(metric: FitHistoricalObservations.Metric, value: Double): Boolean =
        (metric == FitHistoricalObservations.Metric.STRESS && value !in 1.0..100.0) ||
            (metric == FitHistoricalObservations.Metric.RESPIRATION && value <= 0.0) ||
            (metric == FitHistoricalObservations.Metric.SPO2 && value !in 1.0..100.0) ||
            (metric == FitHistoricalObservations.Metric.MONITORING_ACTIVITY_TYPE && value >= 255.0) ||
            (metric in FitProfileFieldRegistry.zeroIsStatus && value <= 0.0) ||
            (metric in FitProfileFieldRegistry.scalarMetrics.values && metric !in FitProfileFieldRegistry.mayBeNegative && value < 0.0)
}

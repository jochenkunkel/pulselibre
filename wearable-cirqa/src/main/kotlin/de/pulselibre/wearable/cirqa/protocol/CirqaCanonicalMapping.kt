package de.pulselibre.wearable.cirqa.protocol

import de.pulselibre.ActiveCaloriesSourceContract
import de.pulselibre.GenericObservationSourceKind
import de.pulselibre.MeasurementAnalysisContract
import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricKind

/** Welle 16B Quest 2/3: pure, non-productive proposal model. Never wired into the productive CIRQA write path. */
enum class CirqaCanonicalTimeBasis { UNKNOWN_DEVICE_MEASUREMENT_TIME }

/** Value semantics that must stay distinct (gauge vs cumulative day counter vs daily target). */
enum class CirqaValueSemantics { REALTIME_GAUGE, REPEATED_DAILY_VALUE, CUMULATIVE_DAY_COUNTER, DAILY_TARGET }

/** Decisions explicitly left to the Owner before any productive CIRQA canonical write can be enabled. */
enum class CirqaMappingDecision {
    DEVICE_MEASUREMENT_TIME_BASIS,
    SAMPLE_IDENTITY_RULE,
    PRODUCTIVE_PATH_ACTIVATION,
    ACTIVE_CALORIES_CONSUMER_KEY,
}

data class CirqaProvenanceProposal(
    val protocolId: String = "garmin-realtime",
    val sourceKind: GenericObservationSourceKind = GenericObservationSourceKind.LIVE,
    /** Null means no attested quality; callers must not invent PROFILE_VALID. */
    val qualityCode: String? = null,
    val vendor: String? = null,
    val decoderVersion: String? = null,
    /** Null: reception time is not a proven device time basis. */
    val timeBasis: String? = null,
)

data class CirqaCanonicalProposal(
    val sourceService: Int,
    val sourceField: String,
    val metricId: String,
    val unit: String,
    val value: Double,
    val valueSemantics: CirqaValueSemantics,
    val sourceValueType: String,
    val timeBasis: CirqaCanonicalTimeBasis = CirqaCanonicalTimeBasis.UNKNOWN_DEVICE_MEASUREMENT_TIME,
    val receivedAtEpochMillis: Long,
    /** Always null until the Owner approves device measurement time; reception time is never copied here. */
    val measuredAtEpochMillis: Long? = null,
    val provenance: CirqaProvenanceProposal = CirqaProvenanceProposal(),
    /** Existing analysis/display catalog kind, null when no aggregation is defined. */
    val metricKind: MetricKind? = null,
)

data class CirqaMappingOmission(
    val sourceField: String,
    val reason: String,
)

data class CirqaMappingResult(
    val sourceService: Int,
    val readingType: String,
    val proposals: List<CirqaCanonicalProposal>,
    val omissions: List<CirqaMappingOmission>,
    val unresolvedDecisions: List<CirqaMappingDecision> = CirqaCanonicalMapping.UNRESOLVED,
)

/**
 * Pure mapping of the actual supported CIRQA realtime reading types (GarminRealtime.Reading, services 6/7/8/10/12/
 * 13/19/20/21) to proposed canonical metric keys/units from MetricCatalog. It is Android-free, tests only the
 * mapping contract, and is intentionally not referenced by any productive writer.
 *
 * Pair-like readings are split only where the decoded field semantics are explicit (bpm/resting_bpm, steps/goal,
 * total/active, moderate/vigorous). Missing optional values are omitted, never replaced by 0. Reception time is
 * retained separately and no measured timestamp is invented; quality/time basis/sample identity remain open Owner
 * decisions. Values are gated only through the existing MeasurementAnalysisContract/MetricCatalog rules (no new
 * medical thresholds).
 */
object CirqaCanonicalMapping {
    val UNRESOLVED = listOf(
        CirqaMappingDecision.DEVICE_MEASUREMENT_TIME_BASIS,
        CirqaMappingDecision.SAMPLE_IDENTITY_RULE,
        CirqaMappingDecision.PRODUCTIVE_PATH_ACTIVATION,
        CirqaMappingDecision.ACTIVE_CALORIES_CONSUMER_KEY,
    )

    fun map(service: Int, reading: GarminRealtime.Reading, receivedAtEpochMillis: Long): CirqaMappingResult {
        val type = reading.javaClass.simpleName
        val expectedService = when (reading) {
            is GarminRealtime.Reading.HeartRate -> GarminRealtime.HEART_RATE_SERVICE
            is GarminRealtime.Reading.Steps -> GarminRealtime.STEPS_SERVICE
            is GarminRealtime.Reading.Calories -> GarminRealtime.CALORIES_SERVICE
            is GarminRealtime.Reading.Intensity -> GarminRealtime.INTENSITY_SERVICE
            is GarminRealtime.Reading.Hrv -> GarminRealtime.HRV_SERVICE
            is GarminRealtime.Reading.Stress -> GarminRealtime.STRESS_SERVICE
            is GarminRealtime.Reading.SpO2 -> GarminRealtime.SPO2_SERVICE
            is GarminRealtime.Reading.BodyBattery -> GarminRealtime.BODY_BATTERY_SERVICE
            is GarminRealtime.Reading.Respiration -> GarminRealtime.RESPIRATION_SERVICE
        }
        if (service != expectedService) {
            return CirqaMappingResult(service, type, emptyList(),
                listOf(CirqaMappingOmission("service", "SERVICE_READING_MISMATCH")))
        }
        if (receivedAtEpochMillis < 0L) {
            return CirqaMappingResult(service, type, emptyList(),
                listOf(CirqaMappingOmission("received_at_ms", "INVALID_RECEIVED_TIME")))
        }
        val proposals = ArrayList<CirqaCanonicalProposal>()
        val omissions = ArrayList<CirqaMappingOmission>()
        fun emit(
            field: String,
            metric: String,
            value: Double,
            semantics: CirqaValueSemantics,
            sourceType: String,
        ) {
            val definition = MetricCatalog.byKey[metric] ?: run {
                omissions += CirqaMappingOmission(field, "UNKNOWN_CATALOG_METRIC")
                return
            }
            // Technical storage admission is explicitly RAW_VALIDATION; no implicit SCIENCE_ANALYSIS fallback.
            val assessment = MeasurementAnalysisContract.assess(
                rawMetric = metric,
                rawUnit = definition.unit,
                rawValue = value,
                qualityCode = null,
                use = MetricCatalog.Use.RAW_VALIDATION,
            )
            if (!assessment.admitted) {
                omissions += CirqaMappingOmission(field, assessment.rejection?.name ?: "REJECTED")
                return
            }
            proposals += CirqaCanonicalProposal(
                sourceService = service,
                sourceField = field,
                metricId = definition.key,
                unit = definition.unit,
                value = value,
                valueSemantics = semantics,
                sourceValueType = sourceType,
                receivedAtEpochMillis = receivedAtEpochMillis,
                metricKind = definition.kind,
            )
        }
        when (reading) {
            is GarminRealtime.Reading.HeartRate -> {
                emit("bpm", MetricCatalog.HEART_RATE.key, reading.bpm.toDouble(),
                    CirqaValueSemantics.REALTIME_GAUGE, "INTEGER_BPM")
                val resting = reading.restingBpm
                if (resting == null) {
                    omissions += CirqaMappingOmission("resting_bpm", "ABSENT_VALUE_NOT_ZERO")
                } else {
                    emit("resting_bpm", MetricCatalog.RESTING_HEART_RATE_DAY.key, resting.toDouble(),
                        CirqaValueSemantics.REPEATED_DAILY_VALUE, "INTEGER_BPM")
                }
            }
            is GarminRealtime.Reading.Steps -> {
                emit("steps", MetricCatalog.STEPS.key, reading.count.toDouble(),
                    CirqaValueSemantics.CUMULATIVE_DAY_COUNTER, "UINT32_COUNTER")
                if (reading.goal <= 0L) {
                    omissions += CirqaMappingOmission("goal", "UNSET_OR_ZERO_TARGET_NOT_EMITTED")
                } else {
                    emit("goal", MetricCatalog.GOAL.key, reading.goal.toDouble(),
                        CirqaValueSemantics.DAILY_TARGET, "UINT32_TARGET")
                }
            }
            is GarminRealtime.Reading.Calories -> {
                emit("total", MetricCatalog.CALORIES_TOTAL.key, reading.total.toDouble(),
                    CirqaValueSemantics.CUMULATIVE_DAY_COUNTER, "UINT32_COUNTER")
                emit("active", ActiveCaloriesSourceContract.LIVE_METRIC_KEY, reading.active.toDouble(),
                    CirqaValueSemantics.CUMULATIVE_DAY_COUNTER, "UINT32_COUNTER")
            }
            is GarminRealtime.Reading.Intensity -> {
                emit("moderate", MetricCatalog.MODERATE_ACTIVITY_MINUTES.key, reading.moderate.toDouble(),
                    CirqaValueSemantics.CUMULATIVE_DAY_COUNTER, "UINT16_COUNTER")
                emit("vigorous", MetricCatalog.VIGOROUS_ACTIVITY_MINUTES.key, reading.vigorous.toDouble(),
                    CirqaValueSemantics.CUMULATIVE_DAY_COUNTER, "UINT16_COUNTER")
            }
            is GarminRealtime.Reading.Hrv -> {
                emit("rr_ms", MetricCatalog.RR_INTERVAL.key, reading.rrMs.toDouble(),
                    CirqaValueSemantics.REALTIME_GAUGE, "UINT16_INTERVAL_MS")
            }
            is GarminRealtime.Reading.Stress -> {
                emit("stress", MetricCatalog.STRESS.key, reading.level.toDouble(),
                    CirqaValueSemantics.REALTIME_GAUGE, "UINT8_DEVICE_SCALE")
            }
            is GarminRealtime.Reading.SpO2 -> {
                emit("spo2_percent", MetricCatalog.SPO2.key, reading.percent.toDouble(),
                    CirqaValueSemantics.REALTIME_GAUGE, "UINT8_PERCENT")
            }
            is GarminRealtime.Reading.BodyBattery -> {
                emit("body_battery", MetricCatalog.BODY_BATTERY.key, reading.level.toDouble(),
                    CirqaValueSemantics.REALTIME_GAUGE, "UINT8_DEVICE_SCALE")
            }
            is GarminRealtime.Reading.Respiration -> {
                emit("breaths_per_min", MetricCatalog.RESPIRATION.key, reading.breathsPerMinute.toDouble(),
                    CirqaValueSemantics.REALTIME_GAUGE, "UINT8_BREATHS_PER_MIN")
            }
        }
        return CirqaMappingResult(service, type, proposals, omissions)
    }
}

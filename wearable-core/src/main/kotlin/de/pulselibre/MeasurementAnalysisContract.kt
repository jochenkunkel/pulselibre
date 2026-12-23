package de.pulselibre

import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricQuality
import de.pulselibre.datenaggregation.MetricSource

/**
 * Explicit result of comparing a stored unit text with the unit required by the central [MetricCatalog].
 * No unknown unit is silently interpreted. Exact/alias do not alter the numeric value; only [Converted] applies a
 * mathematically unique unit conversion.
 */
sealed interface MeasurementUnitResolution {
    data class Exact(val unit: String) : MeasurementUnitResolution
    data class Alias(val declaredUnit: String, val canonicalUnit: String) : MeasurementUnitResolution
    data class Converted(
        val declaredUnit: String,
        val canonicalUnit: String,
        val factor: Double,
        /** Exact divisor counterpart of [factor] when the conversion is naturally a division (e.g. km/h ÷ 3.6). */
        val divisor: Double = 1.0,
    ) : MeasurementUnitResolution
    data class Incompatible(val declaredUnit: String, val expectedUnit: String) : MeasurementUnitResolution
    data class Unknown(val declaredUnit: String, val expectedUnit: String) : MeasurementUnitResolution
}

/**
 * Quality evidence stored alongside a row. This is deliberately distinct from [MetricCatalog]'s per-metric
 * `MetricQuality` classification: a missing provenance never becomes `PROFILE_VALID`, and an unrecognized stored
 * quality code stays unrecognized.
 */
enum class MeasurementQualityEvidence {
    UNATTESTED,
    PROFILE_VALID,
    MISSING_TIMESTAMP,
    OUTSIDE_DISPLAY_RANGE,
    UNRECOGNIZED,
}

enum class MeasurementAnalysisRejection {
    UNKNOWN_METRIC,
    UNKNOWN_UNIT,
    INCOMPATIBLE_UNIT,
    NON_FINITE,
    OUT_OF_RANGE,
    STATUS_CODE,
    INVALID_TIME,
}

/** Safe aggregate diagnostic for regular analysis calls: metric + reason + count only, never values/timestamps. */
data class MeasurementRejectionDiagnostic(
    val metric: String,
    val rejection: MeasurementAnalysisRejection,
    val count: Int,
)

/**
 * Deterministic handover assessment for one stored observation before it is passed to analysis.
 * The original value/unit are retained; [normalizedValue]/[normalizedUnit] are set only for an admitted row (and
 * for a unit alias/conversion as explicitly recorded in [unitResolution]).
 */
data class MeasurementAnalysisAssessment(
    val admitted: Boolean,
    val rejection: MeasurementAnalysisRejection?,
    val canonicalMetric: String?,
    val source: MetricSource?,
    val use: MetricCatalog.Use,
    val normalizedValue: Double?,
    val normalizedUnit: String?,
    val unitResolution: MeasurementUnitResolution?,
    val qualityEvidence: MeasurementQualityEvidence,
    val catalogQuality: MetricQuality?,
    val contextRule: MetricCatalog.ContextRule?,
) {
    init {
        require((rejection == null) == admitted) { "admitted and rejection must be consistent" }
    }
}

/**
 * One explicit transfer rule from stored metric/unit/value/quality to analysis, derived from the existing
 * [MetricCatalog]. It does not create a second metric definition and does not mutate stored data or existing UI/analysis
 * outputs. Context rules are selected by explicit [MetricCatalog.Use]; when a metric has no rule for the requested
 * context, the catalog's RAW_VALIDATION rule is used only for unit/range gating, while catalog quality remains the
 * definition's quality.
 */
object MeasurementAnalysisContract {
    private val knownUnits: Set<String> = buildSet {
        MetricCatalog.definitions.forEach { add(it.unit) }
        // Explicitly accepted mathematical aliases/conversions, anchored to catalog definitions below.
        addAll(setOf("percent", "%", "steps", "count", "km/h"))
    }

    private fun qualityEvidence(code: String?): MeasurementQualityEvidence = when {
        code.isNullOrBlank() -> MeasurementQualityEvidence.UNATTESTED
        code == "PROFILE_VALID" -> MeasurementQualityEvidence.PROFILE_VALID
        code == "MISSING_TIMESTAMP" -> MeasurementQualityEvidence.MISSING_TIMESTAMP
        code == "OUTSIDE_DISPLAY_RANGE" -> MeasurementQualityEvidence.OUTSIDE_DISPLAY_RANGE
        else -> MeasurementQualityEvidence.UNRECOGNIZED
    }

    fun assess(
        rawMetric: String,
        rawUnit: String,
        rawValue: Double,
        qualityCode: String? = null,
        source: MetricSource? = null,
        use: MetricCatalog.Use = MetricCatalog.Use.SCIENCE_ANALYSIS,
    ): MeasurementAnalysisAssessment {
        val quality = qualityEvidence(qualityCode)
        val canonicalMetric = when {
            rawMetric.isBlank() -> null
            source != null -> MetricCatalog.identityOf(source, rawMetric)
            else -> rawMetric.takeIf { MetricCatalog.byKey.containsKey(it) }
        }
        val definition = canonicalMetric?.let { MetricCatalog.byKey[it] }
        if (definition == null) {
            return MeasurementAnalysisAssessment(
                admitted = false,
                rejection = MeasurementAnalysisRejection.UNKNOWN_METRIC,
                canonicalMetric = null, source = source, use = use,
                normalizedValue = null, normalizedUnit = null, unitResolution = null,
                qualityEvidence = quality, catalogQuality = null, contextRule = null,
            )
        }
        val contextRule = MetricCatalog.contextRule(definition.key, use, source)
            ?: MetricCatalog.contextRule(definition.key, use)
            ?: MetricCatalog.contextRule(definition.key, MetricCatalog.Use.RAW_VALIDATION)
        val expectedUnit = contextRule?.unit ?: definition.unit
        val unitResolution = resolveUnit(definition.key, expectedUnit, rawUnit)
        val catalogQuality = contextRule?.quality ?: definition.quality
        if (unitResolution is MeasurementUnitResolution.Unknown) {
            return rejected(definition.key, source, use, MeasurementAnalysisRejection.UNKNOWN_UNIT,
                quality, catalogQuality, contextRule, unitResolution)
        }
        if (unitResolution is MeasurementUnitResolution.Incompatible) {
            return rejected(definition.key, source, use, MeasurementAnalysisRejection.INCOMPATIBLE_UNIT,
                quality, catalogQuality, contextRule, unitResolution)
        }
        if (!rawValue.isFinite()) {
            return rejected(definition.key, source, use, MeasurementAnalysisRejection.NON_FINITE,
                quality, catalogQuality, contextRule, unitResolution)
        }
        val normalized = when (unitResolution) {
            is MeasurementUnitResolution.Converted ->
                if (unitResolution.divisor != 1.0) rawValue / unitResolution.divisor else rawValue * unitResolution.factor
            else -> rawValue
        }
        if (!normalized.isFinite()) {
            return rejected(definition.key, source, use, MeasurementAnalysisRejection.NON_FINITE,
                quality, catalogQuality, contextRule, unitResolution)
        }
        if (contextRule?.statusCodes?.contains(normalized) == true) {
            return rejected(definition.key, source, use, MeasurementAnalysisRejection.STATUS_CODE,
                quality, catalogQuality, contextRule, unitResolution)
        }
        if (contextRule?.range?.contains(normalized) == false) {
            return rejected(definition.key, source, use, MeasurementAnalysisRejection.OUT_OF_RANGE,
                quality, catalogQuality, contextRule, unitResolution)
        }
        return MeasurementAnalysisAssessment(
            admitted = true,
            rejection = null,
            canonicalMetric = definition.key,
            source = source,
            use = use,
            normalizedValue = normalized,
            normalizedUnit = expectedUnit,
            unitResolution = unitResolution,
            qualityEvidence = quality,
            catalogQuality = catalogQuality,
            contextRule = contextRule,
        )
    }

    /**
     * Full observation handover including the stored measurement time. Missing/negative timestamps are technically
     * invalid (`INVALID_TIME`) and never enter analysis; quality codes alone still do not reject a valid timestamp.
     */
    fun assessObservation(
        rawMetric: String,
        rawUnit: String,
        rawValue: Double,
        measuredAtEpochMillis: Long?,
        qualityCode: String? = null,
        source: MetricSource? = null,
        use: MetricCatalog.Use = MetricCatalog.Use.SCIENCE_ANALYSIS,
    ): MeasurementAnalysisAssessment {
        if (measuredAtEpochMillis == null || measuredAtEpochMillis < 0L) {
            val quality = qualityEvidence(qualityCode)
            val canonicalMetric = when {
                rawMetric.isBlank() -> null
                source != null -> MetricCatalog.identityOf(source, rawMetric)
                else -> rawMetric.takeIf { MetricCatalog.byKey.containsKey(it) }
            }
            val definition = canonicalMetric?.let { MetricCatalog.byKey[it] }
            return MeasurementAnalysisAssessment(
                admitted = false,
                rejection = MeasurementAnalysisRejection.INVALID_TIME,
                canonicalMetric = canonicalMetric,
                source = source,
                use = use,
                normalizedValue = null,
                normalizedUnit = null,
                unitResolution = null,
                qualityEvidence = quality,
                catalogQuality = definition?.quality,
                contextRule = null,
            )
        }
        return assess(rawMetric, rawUnit, rawValue, qualityCode, source, use)
    }

    private fun rejected(
        canonicalMetric: String,
        source: MetricSource?,
        use: MetricCatalog.Use,
        rejection: MeasurementAnalysisRejection,
        quality: MeasurementQualityEvidence,
        catalogQuality: MetricQuality,
        contextRule: MetricCatalog.ContextRule?,
        resolution: MeasurementUnitResolution,
    ) = MeasurementAnalysisAssessment(
        admitted = false, rejection = rejection, canonicalMetric = canonicalMetric, source = source, use = use,
        normalizedValue = null, normalizedUnit = null, unitResolution = resolution,
        qualityEvidence = quality, catalogQuality = catalogQuality, contextRule = contextRule,
    )

    private fun resolveUnit(metricKey: String, expectedUnit: String, declaredUnit: String): MeasurementUnitResolution = when {
        declaredUnit == expectedUnit -> MeasurementUnitResolution.Exact(expectedUnit)
        metricKey == "speed" && declaredUnit == "km/h" && expectedUnit == "m/s" ->
            MeasurementUnitResolution.Converted(declaredUnit, expectedUnit, 1.0 / 3.6, 3.6)
        metricKey == "steps" && declaredUnit == "count" && expectedUnit == "steps" ->
            MeasurementUnitResolution.Alias(declaredUnit, expectedUnit)
        metricKey == "steps" && declaredUnit == "steps" && expectedUnit == "count" ->
            MeasurementUnitResolution.Alias(declaredUnit, expectedUnit)
        metricKey == "spo2" && declaredUnit in setOf("percent", "%") && expectedUnit in setOf("percent", "%") ->
            MeasurementUnitResolution.Alias(declaredUnit, expectedUnit)
        declaredUnit in knownUnits -> MeasurementUnitResolution.Incompatible(declaredUnit, expectedUnit)
        else -> MeasurementUnitResolution.Unknown(declaredUnit, expectedUnit)
    }
}

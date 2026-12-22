package de.pulselibre

import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricDefinition
import de.pulselibre.datenaggregation.MetricSource

/**
 * Band (FIT) series a day dialog can show next to live values. Keys and units are the canonical FIT decoder
 * contract of #696 (Garmin profile 21.222.0); status codes never reach these metrics. Respiration is rounded to
 * whole breaths/min for the chart only.
 *
 * This is deliberately a source-specific (FIT band) series contract, not a hardware-neutral measurement type;
 * it therefore belongs to the Android-free cirqa/FIT module. Metric/unit/range are derived from the central
 * MetricCatalog FIT_HISTORY_DISPLAY rules so no second range table remains here.
 */
enum class BandSeries(private val definition: MetricDefinition) {
    HEART_RATE(MetricCatalog.HEART_RATE),
    SPO2(MetricCatalog.SPO2),
    STRESS(MetricCatalog.STRESS),
    RESPIRATION(MetricCatalog.RESPIRATION),
    // #1050: FIT 211/1 (profile: "RHR for today only"); on 13/13 owner days its last value equalled the live
    // resting pulse (service 6), unlike the 7-day average 211/0. Never mixed with 211/0.
    RESTING_HEART_RATE(MetricCatalog.RESTING_HEART_RATE_DAY);

    private val rule: MetricCatalog.ContextRule
        get() = requireNotNull(
            MetricCatalog.contextRule(definition.key, MetricCatalog.Use.FIT_HISTORY_DISPLAY, MetricSource.FIT)
        ) { "missing FIT_HISTORY_DISPLAY rule for ${definition.key}" }

    val metric: String get() = definition.sourceKeys(MetricSource.FIT).single()
    val unit: String get() = requireNotNull(rule.unit) { "missing FIT_HISTORY_DISPLAY unit for ${definition.key}" }
    val range: IntRange
        get() {
            val bounds = requireNotNull(rule.range) { "missing FIT_HISTORY_DISPLAY range for ${definition.key}" }
            return requireNotNull(bounds.min).toInt()..requireNotNull(bounds.max).toInt()
        }

    companion object
}

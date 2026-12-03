package de.pulselibre.datenaggregation

/** Value semantics required by aggregation consumers. */
enum class MetricKind { GAUGE, COUNTER }

/**
 * Source-aware metric rules for aggregation.
 *
 * FIT and live data intentionally have separate allowlists: similarly named
 * measurements from different sources are not interchangeable. Unknown and
 * event/code metrics remain unaggregated by default.
 */
object AggregationMetricPolicy {
    val fit: Map<String, MetricKind> = mapOf(
        "heart_rate" to MetricKind.GAUGE,
        "spo2" to MetricKind.GAUGE,
        "respiration" to MetricKind.GAUGE,
        "stress" to MetricKind.GAUGE,
        "hrv" to MetricKind.GAUGE,
        "resting_heart_rate" to MetricKind.GAUGE,
        "current_day_resting_heart_rate" to MetricKind.GAUGE,
        "speed" to MetricKind.GAUGE,
        "skin_temperature_deviation" to MetricKind.GAUGE,
        "skin_temperature_7_day_deviation" to MetricKind.GAUGE,
        "distance" to MetricKind.COUNTER,
        "active_time" to MetricKind.COUNTER,
        "active_calories" to MetricKind.COUNTER,
        "monitoring_cycles" to MetricKind.COUNTER,
        "moderate_activity_minutes" to MetricKind.COUNTER,
        "vigorous_activity_minutes" to MetricKind.COUNTER
    )

    val live: Map<String, MetricKind> = mapOf(
        "bpm" to MetricKind.GAUGE,
        "resting_bpm" to MetricKind.GAUGE,
        "spo2_percent" to MetricKind.GAUGE,
        "stress" to MetricKind.GAUGE,
        "breaths_per_min" to MetricKind.GAUGE,
        "body_battery" to MetricKind.GAUGE,
        "rr_ms" to MetricKind.GAUGE,
        "goal" to MetricKind.COUNTER,
        "steps" to MetricKind.COUNTER,
        "total" to MetricKind.COUNTER,
        "active" to MetricKind.COUNTER,
        "moderate" to MetricKind.COUNTER,
        "vigorous" to MetricKind.COUNTER
    )

    fun fitKind(metric: String): MetricKind? = fit[metric]

    fun liveKind(metric: String): MetricKind? = live[metric]
}

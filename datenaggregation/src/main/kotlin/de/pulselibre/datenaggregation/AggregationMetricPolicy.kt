package de.pulselibre.datenaggregation

/** Value semantics required by aggregation consumers. */
enum class MetricKind { GAUGE, COUNTER }

/**
 * Source-aware metric rules for aggregation.
 *
 * FIT and live data intentionally have separate allowlists: similarly named
 * measurements from different sources are not interchangeable. Unknown and
 * event/code metrics remain unaggregated by default. The canonical keys,
 * units, semantics and ranges live in [MetricCatalog]; this object derives the
 * historical `fit`/`live` allowlists from that single Android-free definition.
 */
object AggregationMetricPolicy {
    val fit: Map<String, MetricKind> = MetricCatalog.aggregationMap(MetricSource.FIT)

    val live: Map<String, MetricKind> = MetricCatalog.aggregationMap(MetricSource.LIVE)

    fun fitKind(metric: String): MetricKind? = fit[metric]

    fun liveKind(metric: String): MetricKind? = live[metric]
}

package de.pulselibre.datenaggregation

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Vendor-neutral daily aggregation for already validated single-metric samples.
 *
 * Callers choose the [Rule] from the metric semantics (not from the metric name or value range):
 * gauges with repeated daily values use [Rule.GAUGE_MEDIAN]; cumulative day counters use
 * [Rule.CUMULATIVE_COUNTER_MAX] while no reset epoch is evidenced. The rule intentionally does not
 * mix sources and does not fill missing days with zero. Exact repeated (time, value) pairs count once,
 * matching the established legacy daily-value contract; non-finite values are ignored rather than
 * turned into a numeric day value.
 */
object DailySeriesAggregation {
    enum class Rule { GAUGE_MEDIAN, CUMULATIVE_COUNTER_MAX }

    data class Sample(val time: Instant, val value: Double)

    fun group(samples: List<Sample>, zone: ZoneId, rule: Rule): Map<LocalDate, Double> {
        val valid = samples
            .filter { it.value.isFinite() }
            .distinctBy { it.time to it.value }
        return valid
            .groupBy({ it.time.atZone(zone).toLocalDate() }, { it.value })
            .mapValues { (_, values) ->
                when (rule) {
                    Rule.GAUGE_MEDIAN -> median(values)
                    Rule.CUMULATIVE_COUNTER_MAX -> values.max()
                }
            }
    }

    fun median(values: List<Double>): Double {
        require(values.isNotEmpty())
        val ordered = values.sorted()
        val middle = ordered.size / 2
        return if (ordered.size % 2 == 1) ordered[middle]
        else (ordered[middle - 1] + ordered[middle]) / 2.0
    }
}

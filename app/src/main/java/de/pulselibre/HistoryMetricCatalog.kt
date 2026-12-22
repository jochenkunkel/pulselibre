package de.pulselibre

import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricDefinition
import de.pulselibre.datenaggregation.MetricSource

/**
 * One chart per measure (#763): every spec lists the live and band metric keys of `unified_measurements` that mean
 * the same physical quantity, so heart rate, SpO₂, stress … each get exactly one diagram whatever the origin.
 * Metrics whose live and band semantics differ (band daily counters, activity totals) are deliberately left out.
 * Units, aliases and History display ranges now come from the central Android-free MetricCatalog.
 */
object HistoryMetricCatalog {
    data class Spec(
        val key: String,
        /** German title; translated via [DomainText] and used for the icon. */
        val title: String,
        val unit: String,
        val metrics: Set<String>,
        /** Plausible value range; values outside are not plotted (sentinels, status codes). */
        val minValid: Double,
        val maxValid: Double,
        val hardMaximum: Int,
        /** Expanded when the user never chose otherwise (#764). */
        val defaultExpanded: Boolean,
        /** Shown even without data, so the main measures never silently vanish. */
        val alwaysShown: Boolean = false
    )

    private fun displaySpec(
        key: String,
        title: String,
        definition: MetricDefinition,
        defaultExpanded: Boolean,
        alwaysShown: Boolean = false
    ): Spec {
        val rule = requireNotNull(
            MetricCatalog.contextRule(definition.key, MetricCatalog.Use.HISTORY_DISPLAY)
        ) { "missing HISTORY_DISPLAY rule for ${definition.key}" }
        val range = requireNotNull(rule.range) { "missing HISTORY_DISPLAY range for ${definition.key}" }
        val metrics = definition.sourceKeys(MetricSource.FIT) + definition.sourceKeys(MetricSource.LIVE)
        return Spec(
            key = key,
            title = title,
            unit = requireNotNull(rule.unit),
            metrics = metrics,
            minValid = requireNotNull(range.min),
            maxValid = requireNotNull(range.max),
            hardMaximum = requireNotNull(rule.hardMaximum),
            defaultExpanded = defaultExpanded,
            alwaysShown = alwaysShown
        )
    }

    val SPECS: List<Spec> = listOf(
        displaySpec("heart_rate", "Herzfrequenz", MetricCatalog.HEART_RATE, true, alwaysShown = true),
        displaySpec("spo2", "Sauerstoffsättigung · SpO₂", MetricCatalog.SPO2, true, alwaysShown = true),
        displaySpec("stress", "Stress", MetricCatalog.STRESS, false),
        displaySpec("respiration", "Atemfrequenz", MetricCatalog.RESPIRATION, false),
        displaySpec("resting_heart_rate", "Ruhepuls", MetricCatalog.RESTING_HEART_RATE_DAY, false),
        displaySpec("hrv", "HRV (ms)", MetricCatalog.HRV, false),
        displaySpec("body_battery", "Body Battery", MetricCatalog.BODY_BATTERY, false)
    )

    val ALL_METRICS: Set<String> = SPECS.flatMap { it.metrics }.toSet()

    /** Section key of the "all data" table in the History layout. */
    const val ALL_DATA_SECTION = "all_data"

    /** Chart specs the History screen shows; null = every spec (callers without a layout). */
    fun specsFor(sections: Set<String>?): List<Spec> = if (sections == null) SPECS else SPECS.filter { it.key in sections }

    fun includesAllData(sections: Set<String>?): Boolean = sections == null || ALL_DATA_SECTION in sections

    fun specFor(metric: String): Spec? = SPECS.firstOrNull { metric in it.metrics }

    /** Groups (metric, time, value) rows into one ascending, range-checked series per spec; one pass, no extra query. */
    fun group(rows: List<Triple<String, Long, Double>>): Map<String, List<HistoryPoint>> {
        val out = LinkedHashMap<String, MutableList<HistoryPoint>>()
        for ((metric, time, value) in rows) {
            val spec = specFor(metric) ?: continue
            if (value.isNaN() || value < spec.minValid || value > spec.maxValid) continue
            out.getOrPut(spec.key) { ArrayList() }.add(HistoryPoint(java.time.Instant.ofEpochMilli(time), Math.round(value).toInt()))
        }
        out.values.forEach { list -> list.sortBy { it.receivedAt } }
        return out
    }
}

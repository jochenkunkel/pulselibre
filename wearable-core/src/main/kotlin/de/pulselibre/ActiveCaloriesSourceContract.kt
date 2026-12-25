package de.pulselibre

/**
 * Explicit source contract for active calories. LIVE device counters and FIT history calories are different
 * sources with different metric keys; they must never be aliased, merged or added silently. This contract prepares
 * the decision for the owner (D3) and is not a productive reader switch.
 */
enum class ActiveCaloriesSource(val metricKey: String, val description: String) {
    LIVE_DEVICE_COUNTER("calories_active_live", "CIRQA/Garmin realtime service 8 active day counter"),
    FIT_HISTORY("active_calories", "FIT profile active-calories history metric"),
}

object ActiveCaloriesSourceContract {
    const val LIVE_METRIC_KEY: String = "calories_active_live"
    const val FIT_METRIC_KEY: String = "active_calories"

    fun sourceForMetricKey(metricKey: String): ActiveCaloriesSource? =
        ActiveCaloriesSource.entries.firstOrNull { it.metricKey == metricKey }

    fun metricKey(source: ActiveCaloriesSource): String = source.metricKey

    fun metricKeysAreDistinct(): Boolean = LIVE_METRIC_KEY != FIT_METRIC_KEY

    /** No reader may treat LIVE and FIT active calories as one value or sum them without an explicit Owner decision. */
    fun silentMergeOrSumAllowed(): Boolean = false

    fun areDistinctSources(first: ActiveCaloriesSource, second: ActiveCaloriesSource): Boolean = first != second
}

package de.pulselibre

import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricSource

/** App/storage mapping for resting-pulse day sources; pure day selection lives in wearable-core. */
internal object RestingPulseSources {
    /** FIT 211/1 daily value; the 7-day average 211/0 is never a day source. */
    val BAND_DAY_METRIC: String = MetricCatalog.RESTING_HEART_RATE_DAY.sourceKeys(MetricSource.FIT).single()
    val LIVE_METRIC: String = MetricCatalog.RESTING_HEART_RATE_DAY.sourceKeys(MetricSource.LIVE).single()
    val SEVEN_DAY_METRIC: String = MetricCatalog.RESTING_HEART_RATE.sourceKeys(MetricSource.FIT).single()
    val DAY_SOURCES: Set<String> = setOf(BAND_DAY_METRIC, LIVE_METRIC)
}

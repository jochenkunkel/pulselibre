package de.pulselibre

import java.time.Instant

/** Supplies stored samples for complete local-day trend windows; aggregation stays in the pure domain path. */
internal fun interface DailyValueReadPort {
    fun read(metric: DashboardMeasurement, startInclusive: Instant, endExclusive: Instant): List<Pair<Instant, Double>>
}

package de.pulselibre.datenaggregation

import java.time.Duration

/** An age limit is measured from the observation timestamp, not from rollup creation. */
data class Retention(val enabled: Boolean, val keepFor: Duration?) {
    init { require(keepFor == null || (!keepFor.isNegative && !keepFor.isZero)) }
    fun keeps(age: Duration): Boolean = enabled && (keepFor == null || age < keepFor)
}

enum class Resolution(val minutes: Int) {
    FIVE_MINUTES(5), FIFTEEN_MINUTES(15), HOUR(60), THREE_HOURS(180), DAY(0)
}

/** The raw value is always collected; the number of days it is retained is configurable. */
data class AggregationPolicy(
    val rawRetention: Duration = Duration.ofDays(3),
    val tiers: Map<Resolution, Retention> = defaults()
) {
    init {
        require(!rawRetention.isNegative && !rawRetention.isZero)
        require(tiers.keys == Resolution.entries.toSet()) { "Every resolution needs an explicit policy" }
    }

    fun activeAt(resolution: Resolution, age: Duration): Boolean =
        tiers.getValue(resolution).keeps(age)

    companion object {
        fun defaults(): Map<Resolution, Retention> = mapOf(
            Resolution.FIVE_MINUTES to Retention(true, Duration.ofDays(10)),
            Resolution.FIFTEEN_MINUTES to Retention(true, Duration.ofDays(15)),
            Resolution.HOUR to Retention(true, Duration.ofDays(30)),
            Resolution.THREE_HOURS to Retention(true, Duration.ofDays(365)),
            Resolution.DAY to Retention(true, null)
        )
    }
}

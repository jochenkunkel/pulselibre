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

/**
 * Module-owned rules for retiring an expired child tier. Persistence adapters
 * still prove exact stored coverage and perform the transaction; this policy
 * only chooses which enabled, longer-lived tier can replace the child.
 */
object RetentionPolicy {
    /**
     * Start of the local calendar day [days] days before [now]'s local day: the raw-retention boundary.
     * Calendar days, not 24-hour multiples, so a DST change never shifts the boundary by an hour (#859).
     */
    fun calendarCutoff(now: java.time.Instant, days: Int, zone: java.time.ZoneId): java.time.Instant {
        require(days >= 0)
        return now.atZone(zone).toLocalDate().minusDays(days.toLong()).atStartOfDay(zone).toInstant()
    }

    fun calendarCutoffMs(nowMs: Long, days: Int, zone: java.time.ZoneId): Long =
        calendarCutoff(java.time.Instant.ofEpochMilli(nowMs), days, zone).toEpochMilli()

    /** Candidate replacement tiers, ordered from finest to coarsest. */
    fun replacementTiers(child: Resolution): List<Resolution> = when (child) {
        Resolution.FIVE_MINUTES -> listOf(Resolution.FIFTEEN_MINUTES, Resolution.HOUR,
            Resolution.THREE_HOURS, Resolution.DAY)
        Resolution.FIFTEEN_MINUTES -> listOf(Resolution.HOUR, Resolution.THREE_HOURS, Resolution.DAY)
        Resolution.HOUR -> listOf(Resolution.THREE_HOURS, Resolution.DAY)
        Resolution.THREE_HOURS -> listOf(Resolution.DAY)
        Resolution.DAY -> emptyList()
    }

    /**
     * Returns enabled tiers whose retention strictly outlives the child.
     * Unlimited retention is represented by `keepFor == null`.
     */
    fun longerLivedReplacements(child: Resolution, tiers: Map<Resolution, Retention>): List<Resolution> {
        val childRule = tiers[child] ?: return emptyList()
        if (!childRule.enabled) return emptyList()
        val childRetention = childRule.keepFor ?: return emptyList()
        return replacementTiers(child).filter { candidate ->
            val rule = tiers[candidate] ?: return@filter false
            rule.enabled && (rule.keepFor == null || rule.keepFor > childRetention)
        }
    }
}

/** The raw value is always collected; the number of days it is retained is configurable. */
data class AggregationPolicy(
    /** `null` means raw observations are kept without a time limit. */
    val rawRetention: Duration? = Duration.ofDays(3),
    val tiers: Map<Resolution, Retention> = defaults()
) {
    init {
        require(rawRetention == null || (!rawRetention.isNegative && !rawRetention.isZero))
        require(tiers.keys == Resolution.entries.toSet()) { "Every resolution needs an explicit policy" }
    }

    fun retainsRaw(age: Duration): Boolean = rawRetention?.let { age < it } ?: true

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

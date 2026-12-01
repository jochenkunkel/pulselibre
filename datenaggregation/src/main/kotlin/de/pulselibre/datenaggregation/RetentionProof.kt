package de.pulselibre.datenaggregation

import java.time.Instant
import java.time.ZoneId

/** Identity and ownership must be established by the persistence adapter, never inferred from age. */
data class RetentionSample(
    val identity: String,
    val time: Instant,
    val value: Double,
    val ownership: Ownership,
    val provenanceVerified: Boolean
) {
    enum class Ownership { MONITORING, ACTIVITY, SLEEP, UNKNOWN }
}

/** A deletion proposal is for a whole completed series-day, never an arbitrary subset of a bucket. */
object RetentionProof {
    enum class Blocker { EMPTY, NOT_EXPIRED, UNPROVEN_ORIGIN, PROTECTED, DUPLICATE_IDENTITY, NO_PERMANENT_TIER, MISSING_REPLACEMENT }

    data class Result(val identities: Set<String>, val blocker: Blocker?) {
        val eligible: Boolean get() = blocker == null && identities.isNotEmpty()
    }

    fun verify(
        samples: List<RetentionSample>,
        dayStart: Instant,
        dayEnd: Instant,
        now: Instant,
        zone: ZoneId,
        rawCutoff: Instant,
        policy: Map<Resolution, Retention>,
        stored: Map<Resolution, List<Bucket>>
    ): Result {
        fun blocked(reason: Blocker) = Result(emptySet(), reason)
        if (samples.isEmpty()) return blocked(Blocker.EMPTY)
        if (dayEnd > rawCutoff || dayEnd > now || dayStart >= dayEnd ||
            AggregationEngine.bounds(dayStart, Resolution.DAY, zone) != (dayStart to dayEnd) ||
            samples.any { it.time < dayStart || it.time >= dayEnd || !it.value.isFinite() }) return blocked(Blocker.NOT_EXPIRED)
        if (samples.any { !it.provenanceVerified }) return blocked(Blocker.UNPROVEN_ORIGIN)
        if (samples.any { it.ownership != RetentionSample.Ownership.MONITORING }) return blocked(Blocker.PROTECTED)
        val identities = samples.map { it.identity }.toSet()
        if (identities.size != samples.size || identities.any { it.isBlank() }) return blocked(Blocker.DUPLICATE_IDENTITY)
        // A finite or disabled last tier cannot promise permanent replacement.
        if (policy[Resolution.DAY]?.let { it.enabled && it.keepFor == null } != true)
            return blocked(Blocker.NO_PERMANENT_TIER)
        val values = samples.map { Sample(it.time, it.value) }
        for ((tier, rule) in policy) {
            if (!rule.enabled) continue
            val expected = AggregationEngine.aggregate(values, tier, zone, dayEnd).filter { bucket ->
                rule.keepFor?.let { bucket.end > now.minus(it) } ?: true
            }
            val available = stored[tier].orEmpty()
            // Reject overlapping or duplicate stored buckets and missing exact boundaries.
            if (available.sortedBy { it.start }.zipWithNext().any { (a,b) -> a.end > b.start })
                return blocked(Blocker.MISSING_REPLACEMENT)
            if (expected.any { e -> available.none { a -> a.start == e.start && a.end == e.end &&
                    AggregationEngine.coversExactly(a, listOf(e)) } }) return blocked(Blocker.MISSING_REPLACEMENT)
        }
        return Result(identities, null)
    }
}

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
            val available = stored[tier].orEmpty()
            // Disabled tiers may have legacy rows that are deliberately kept
            // until an explicit cleanup decision. Their presence blocks raw
            // deletion so stale disabled buckets cannot surface as extra data.
            if (!rule.enabled) {
                if (available.isNotEmpty()) return blocked(Blocker.MISSING_REPLACEMENT)
                continue
            }
            val expected = AggregationEngine.aggregate(values, tier, zone, dayEnd).filter { bucket ->
                rule.keepFor?.let { bucket.end > now.minus(it) } ?: true
            }
            // A deletion needs a complete, unambiguous representation at every
            // enabled retained tier. Extra stale buckets are just as dangerous
            // as missing ones because chart selection could show both versions.
            if (available.sortedBy { it.start }.zipWithNext().any { (a,b) -> a.end > b.start })
                return blocked(Blocker.MISSING_REPLACEMENT)
            // An enabled but expired tier no longer promises stored coverage. Its rows may
            // already have been pruned independently; requiring them here would prevent
            // raw deletion forever even when every still-retained tier proves replacement.
            // Conversely, any stale row in an expired tier is rejected above by the
            // expected-size check so it cannot surface as an obsolete display candidate.
            if (available.size != expected.size || expected.any { e -> available.none { a -> a.start == e.start && a.end == e.end &&
                    AggregationEngine.coversExactly(a, listOf(e)) } }) return blocked(Blocker.MISSING_REPLACEMENT)
        }
        return Result(identities, null)
    }
}

/** A stored coarser bucket and every child bucket persisted wholly inside it. */
data class ReplacementCandidate(
    val resolution: Resolution,
    val parent: Bucket,
    val children: List<Bucket>
)

/** Pure proof that expired child rollups can be retired without losing statistics. */
object ReplacementProof {
    enum class Blocker {
        CHILD_DISABLED_OR_UNLIMITED, CHILD_NOT_EXPIRED, NO_LONGER_LIVED_TIER,
        INCOMPLETE_COVERAGE
    }

    data class Result(val children: List<Bucket>, val blocker: Blocker?) {
        val eligible: Boolean get() = blocker == null && children.isNotEmpty()
    }

    /**
     * The persistence adapter supplies candidate rows from SQLite. This method owns
     * the domain decision: only an expired child tier with an enabled, longer-lived
     * replacement and exact complete child coverage is eligible for deletion.
     */
    fun verifyExpiredChildren(
        childTier: Resolution,
        child: Bucket,
        now: Instant,
        policy: Map<Resolution, Retention>,
        candidates: List<ReplacementCandidate>
    ): Result {
        fun blocked(reason: Blocker) = Result(emptyList(), reason)
        val childRule = policy[childTier] ?: return blocked(Blocker.CHILD_DISABLED_OR_UNLIMITED)
        val childRetention = childRule.keepFor
        if (!childRule.enabled || childRetention == null)
            return blocked(Blocker.CHILD_DISABLED_OR_UNLIMITED)
        val childCutoff = now.minus(childRetention)
        if (child.end > childCutoff) return blocked(Blocker.CHILD_NOT_EXPIRED)

        val allowed = RetentionPolicy.longerLivedReplacements(childTier, policy).toSet()
        if (allowed.isEmpty()) return blocked(Blocker.NO_LONGER_LIVED_TIER)
        for (candidate in candidates) {
            if (candidate.resolution !in allowed) continue
            val parentRule = policy[candidate.resolution] ?: continue
            if (!parentRule.enabled || parentRule.keepFor?.let { candidate.parent.end <= now.minus(it) } == true)
                continue
            val parent = candidate.parent
            if (parent.start >= parent.end || child.start < parent.start || child.end > parent.end)
                continue
            val children = candidate.children.sortedBy { it.start }
            if (children.isEmpty()) continue
            if (children.none { it == child }) continue
            if (children.any { it.end > childCutoff }) continue
            if (children.any { it.start < parent.start || it.end > parent.end || it.start >= it.end }) continue
            if (children.zipWithNext().any { (left, right) -> left.end > right.start }) continue
            if (AggregationEngine.coversExactly(parent, children)) return Result(children, null)
        }
        return blocked(Blocker.INCOMPLETE_COVERAGE)
    }
}

/** A rollup row already stored for the same series and tier. */
data class StoredRollup(val startMs: Long, val endMs: Long, val count: Long)

/** Pure rule whether a recomputed rollup may overwrite what is stored for its series and tier (#859). */
object RollupOverwrite {
    /**
     * Never overwrite a bucket frozen by selective retention (its raw values are gone), and never replace a stored
     * row that is shaped differently or holds more values: a recomputation from fewer raw values would lose data.
     */
    fun mayReplace(frozen: Boolean, startMs: Long, endMs: Long, count: Long, stored: List<StoredRollup>): Boolean =
        !frozen && stored.none { it.startMs < endMs && it.endMs > startMs &&
            (it.startMs != startMs || it.endMs != endMs || it.count > count) }
}

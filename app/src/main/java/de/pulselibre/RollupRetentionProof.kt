package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import de.pulselibre.datenaggregation.AggregationEngine
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.Retention
import java.time.Instant

/** Proves that an expired aggregate tier has a complete, longer-lived coarser replacement. */
internal object RollupRetentionProof {
    data class Bucket(
        val start: Long, val end: Long, val count: Long, val sum: Double,
        val minimum: Double, val maximum: Double, val lastMs: Long, val lastValue: Double
    ) {
        fun statistics() = de.pulselibre.datenaggregation.Bucket(
            Instant.ofEpochMilli(start), Instant.ofEpochMilli(end), count, sum,
            minimum, maximum, Instant.ofEpochMilli(lastMs), lastValue
        )
    }

    /** Returns the expired child buckets that can be removed together, or empty without proof. */
    fun expiredChildrenCovered(
        db: SQLiteDatabase, device: String, metric: String, unit: String,
        childTier: Resolution, child: Bucket, nowMs: Long,
        policy: Map<Resolution, Retention>, live: Boolean
    ): List<Bucket> {
        val childRule = policy[childTier] ?: return emptyList()
        val childRetention = childRule.keepFor ?: return emptyList()
        if (!childRule.enabled) return emptyList()
        val childUntil = nowMs - childRetention.toMillis()
        if (child.end > childUntil) return emptyList()

        val parents = parentTiers(childTier).filter { parentTier ->
            val rule = policy[parentTier]
            val parentRetention = rule?.keepFor
            rule != null && rule.enabled &&
                (parentRetention == null || parentRetention > childRetention)
        }
        for (parentTier in parents) {
            val parentRule = policy.getValue(parentTier)
            val parentTable = table(parentTier, live)
            val parentColumn = tierColumn(parentTier)
            val parentRows = db.rawQuery(
                """SELECT bucket_start_ms,bucket_end_ms,value_count,value_sum,value_min,value_max,last_ms,last_value
                   FROM $parentTable WHERE device_id=? AND metric=? AND unit=? AND $parentColumn=?
                     AND bucket_start_ms<=? AND bucket_end_ms>=?""",
                arrayOf(device, metric, unit, tierValue(parentTier).toString(), child.start.toString(), child.end.toString())
            ).use { cursor ->
                buildList { while (cursor.moveToNext()) add(read(cursor)) }
            }
            for (parent in parentRows) {
                if (parent.start > child.start || parent.end < child.end) continue
                val parentRetention = parentRule.keepFor
                if (parentRetention != null && parent.end <= nowMs - parentRetention.toMillis()) continue

                val childTable = table(childTier, live)
                val childColumn = tierColumn(childTier)
                val siblings = db.rawQuery(
                    """SELECT bucket_start_ms,bucket_end_ms,value_count,value_sum,value_min,value_max,last_ms,last_value
                       FROM $childTable WHERE device_id=? AND metric=? AND unit=? AND $childColumn=?
                         AND bucket_start_ms>=? AND bucket_end_ms<=? ORDER BY bucket_start_ms""",
                    arrayOf(device, metric, unit, tierValue(childTier).toString(), parent.start.toString(), parent.end.toString())
                ).use { cursor -> buildList { while (cursor.moveToNext()) add(read(cursor)) } }
                if (siblings.isEmpty() || siblings.any { it.end > childUntil }) continue

                // Refuse malformed/overlapping persisted intervals that cross the parent boundary.
                val crossing = db.rawQuery(
                    """SELECT 1 FROM $childTable WHERE device_id=? AND metric=? AND unit=? AND $childColumn=?
                         AND bucket_start_ms<? AND bucket_end_ms>? AND (bucket_start_ms<? OR bucket_end_ms>?) LIMIT 1""",
                    arrayOf(device, metric, unit, tierValue(childTier).toString(), parent.end.toString(), parent.start.toString(),
                        parent.start.toString(), parent.end.toString())
                ).use { it.moveToFirst() }
                if (crossing) continue
                if (AggregationEngine.coversExactly(parent.statistics(), siblings.map { it.statistics() })) return siblings
            }
        }
        return emptyList()
    }

    private fun parentTiers(tier: Resolution): List<Resolution> = when (tier) {
        Resolution.FIVE_MINUTES -> listOf(Resolution.FIFTEEN_MINUTES, Resolution.HOUR, Resolution.THREE_HOURS, Resolution.DAY)
        Resolution.FIFTEEN_MINUTES -> listOf(Resolution.HOUR, Resolution.THREE_HOURS, Resolution.DAY)
        Resolution.HOUR -> listOf(Resolution.THREE_HOURS, Resolution.DAY)
        Resolution.THREE_HOURS -> listOf(Resolution.DAY)
        Resolution.DAY -> emptyList()
    }

    private fun table(tier: Resolution, live: Boolean): String = when (tier) {
        Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES ->
            if (live) FineObservationRollups.LIVE_TABLE else FineObservationRollups.TABLE
        Resolution.HOUR, Resolution.THREE_HOURS, Resolution.DAY -> if (live) LiveRollups.TABLE else ObservationRollups.TABLE
    }

    private fun tierColumn(tier: Resolution): String = when (tier) {
        Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES -> "tier_minutes"
        Resolution.HOUR, Resolution.THREE_HOURS, Resolution.DAY -> "tier_hours"
    }

    private fun tierValue(tier: Resolution): Int = when (tier) {
        Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES -> tier.minutes
        Resolution.HOUR, Resolution.THREE_HOURS -> tier.minutes / 60
        Resolution.DAY -> 24
    }

    private fun read(cursor: android.database.Cursor) = Bucket(
        cursor.getLong(0), cursor.getLong(1), cursor.getLong(2), cursor.getDouble(3),
        cursor.getDouble(4), cursor.getDouble(5), cursor.getLong(6), cursor.getDouble(7)
    )
}

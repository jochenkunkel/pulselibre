package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import de.pulselibre.datenaggregation.AggregationEngine
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.Sample
import java.time.Instant
import java.time.ZoneId

/**
 * #859 additive 5m/15m FIT aggregation adapter.
 *
 * Never deletes source observations. The new table is separate from the #810
 * 1h/3h/day table and its backup format, so legacy restore is unaffected.
 * Only metrics explicitly allowed by ObservationRollups are aggregated.
 * Recomputes a completed local day atomically for late/reimported samples.
 */
object FineObservationRollups {
    const val TABLE = "observation_fine_rollups"
    private const val VERSION = 1

    fun ensureSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
            device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
            tier_minutes INTEGER NOT NULL CHECK(tier_minutes IN (5, 15)),
            bucket_start_ms INTEGER NOT NULL, bucket_end_ms INTEGER NOT NULL,
            value_count INTEGER NOT NULL CHECK(value_count > 0),
            value_sum REAL NOT NULL, value_min REAL NOT NULL, value_max REAL NOT NULL,
            last_ms INTEGER NOT NULL, last_value REAL NOT NULL,
            aggregation_version INTEGER NOT NULL,
            PRIMARY KEY(device_id, metric, unit, tier_minutes, bucket_start_ms)
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS ${TABLE}_time ON $TABLE(tier_minutes, bucket_start_ms)")
    }

    /**
     * Rebuild completed buckets in [fromMs, toMs) using current raw observations.
     * Caller controls scheduling, cancellation, and retention. In particular,
     * this method must not run inside a concurrent restore/reset operation.
     */
    fun recompute(db: SQLiteDatabase, zone: ZoneId, fromMs: Long, toMs: Long,
                  completeBeforeMs: Long, tiers: Set<Resolution> = setOf(
                      Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES)): Int {
        require(fromMs >= 0 && toMs >= fromMs)
        require(tiers.all { it == Resolution.FIVE_MINUTES || it == Resolution.FIFTEEN_MINUTES })
        ensureSchema(db)
        val data = HashMap<Triple<String, String, String>, MutableList<Sample>>()
        val metrics = ObservationRollups.KINDS.keys.joinToString(",") { "'$it'" }
        db.rawQuery("""SELECT device_id, metric, unit, measured_at_ms, value
            FROM observations WHERE metric IN ($metrics)
            AND measured_at_ms >= ? AND measured_at_ms < ?""",
            arrayOf(fromMs.toString(), toMs.toString())).use { c ->
            while (c.moveToNext()) {
                val value = c.getDouble(4)
                if (value.isFinite()) {
                    val key = Triple(c.getString(0), c.getString(1), c.getString(2))
                    data.getOrPut(key) { mutableListOf() } +=
                        Sample(Instant.ofEpochMilli(c.getLong(3)), value)
                }
            }
        }
        var written = 0
        db.beginTransaction()
        try {
            for (tier in tiers) {
                val minutes = tier.minutes
                // Only replace buckets completely contained in the requested
                // range. Partial edge buckets are deliberately left untouched.
                db.execSQL("""DELETE FROM $TABLE WHERE tier_minutes = ?
                    AND bucket_start_ms >= ? AND bucket_end_ms <= ?""",
                    arrayOf<Any>(minutes, fromMs, toMs))
                val stmt = db.compileStatement("""INSERT OR REPLACE INTO $TABLE
                    (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
                    value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""")
                for ((key, samples) in data) {
                    for (bucket in AggregationEngine.aggregate(samples, tier, zone,
                            Instant.ofEpochMilli(minOf(toMs, completeBeforeMs)))) {
                        if (bucket.start.toEpochMilli() < fromMs ||
                            bucket.end.toEpochMilli() > toMs) continue
                        stmt.clearBindings()
                        stmt.bindString(1, key.first)
                        stmt.bindString(2, key.second)
                        stmt.bindString(3, key.third)
                        stmt.bindLong(4, minutes.toLong())
                        stmt.bindLong(5, bucket.start.toEpochMilli())
                        stmt.bindLong(6, bucket.end.toEpochMilli())
                        stmt.bindLong(7, bucket.count)
                        stmt.bindDouble(8, bucket.sum)
                        stmt.bindDouble(9, bucket.minimum)
                        stmt.bindDouble(10, bucket.maximum)
                        stmt.bindLong(11, bucket.lastTime.toEpochMilli())
                        stmt.bindDouble(12, bucket.lastValue)
                        stmt.bindLong(13, VERSION.toLong())
                        stmt.executeInsert()
                        written++
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return written
    }
}

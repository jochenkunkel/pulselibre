package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * #810 step 3 (owner approval 29.11.2026): rollups of the measurement values in 1 h, 3 h and 1 day buckets, additive only –
 * nothing is deleted here. Buckets follow the local clock (a 3 h bucket is 00–03, 03–06 … local time; DST days have 23 or
 * 25 hours, no artificial 24 h day). Only completed buckets are written. The job is idempotent and recomputes a local day
 * whenever a value of that day arrived after the day's rollups were computed (late FIT import, re-import, correction).
 *
 * Aggregation contract: per device, metric, unit and bucket count, sum, min, max, first/last time and last value.
 * Mean = sum / count (never a mean of means). Counter metrics (cumulative within the band's day, e.g. distance) are only
 * meaningful through their last value; codes/events (sleep stages, activity codes, profile codes) are not rolled up.
 * Rules: docs/protocol/data-model/OBSERVATION_ROLLUPS.md
 */
object ObservationRollups {
    const val AGGREGATION_VERSION = 1
    const val TABLE = "observation_rollups"
    val TIERS_HOURS = listOf(1, 3, 24)

    enum class Kind { GAUGE, COUNTER }

    /** Metrics that are rolled up; everything else (codes, events, activity summaries) stays raw only. */
    val KINDS: Map<String, Kind> = mapOf(
        "heart_rate" to Kind.GAUGE, "spo2" to Kind.GAUGE, "respiration" to Kind.GAUGE, "stress" to Kind.GAUGE,
        "hrv" to Kind.GAUGE, "resting_heart_rate" to Kind.GAUGE, "current_day_resting_heart_rate" to Kind.GAUGE,
        "speed" to Kind.GAUGE, "skin_temperature_deviation" to Kind.GAUGE, "skin_temperature_7_day_deviation" to Kind.GAUGE,
        "distance" to Kind.COUNTER, "active_time" to Kind.COUNTER, "active_calories" to Kind.COUNTER,
        "monitoring_cycles" to Kind.COUNTER, "moderate_activity_minutes" to Kind.COUNTER, "vigorous_activity_minutes" to Kind.COUNTER
    )

    /** Start of the local bucket of [tierHours] that contains [ms]. */
    fun bucketStart(ms: Long, tierHours: Int, zone: ZoneId): Long {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        val day = t.truncatedTo(ChronoUnit.DAYS)
        if (tierHours == 24) return day.toInstant().toEpochMilli()
        val hour = (t.hour / tierHours) * tierHours
        return localHour(day, hour).toInstant().toEpochMilli()
    }

    /** End (exclusive) of the bucket starting at [startMs]; follows the local clock across DST changes. */
    fun bucketEnd(startMs: Long, tierHours: Int, zone: ZoneId): Long {
        val s = Instant.ofEpochMilli(startMs).atZone(zone)
        val day = s.truncatedTo(ChronoUnit.DAYS)
        if (tierHours == 24) return day.plusDays(1).toInstant().toEpochMilli()
        val nextHour = s.hour + tierHours
        return if (nextHour >= 24) day.plusDays(1).toInstant().toEpochMilli() else localHour(day, nextHour).toInstant().toEpochMilli()
    }

    /** The first instant whose local hour is [hour] (a skipped DST hour maps to the next existing one). */
    private fun localHour(day: ZonedDateTime, hour: Int): ZonedDateTime =
        day.withHour(hour).let { if (it.hour < hour) it.plusHours(1).withMinute(0) else it }

    data class Value(val ms: Long, val value: Double)

    data class Rollup(val deviceId: String, val metric: String, val unit: String, val tierHours: Int, val startMs: Long, val endMs: Long,
                      val count: Long, val sum: Double, val min: Double, val max: Double, val firstMs: Long, val lastMs: Long, val lastValue: Double) {
        val mean get() = sum / count
    }

    /** Pure aggregation of one series into the buckets of one tier; only buckets ending at or before [completeBeforeMs]. */
    fun aggregate(deviceId: String, metric: String, unit: String, values: List<Value>, tierHours: Int, zone: ZoneId, completeBeforeMs: Long): List<Rollup> =
        values.filter { it.value.isFinite() }.groupBy { bucketStart(it.ms, tierHours, zone) }.mapNotNull { (start, vs) ->
            val end = bucketEnd(start, tierHours, zone)
            if (end > completeBeforeMs) return@mapNotNull null
            val sorted = vs.sortedBy { it.ms }
            Rollup(deviceId, metric, unit, tierHours, start, end, sorted.size.toLong(), sorted.sumOf { it.value },
                sorted.minOf { it.value }, sorted.maxOf { it.value }, sorted.first().ms, sorted.last().ms, sorted.last().value)
        }.sortedBy { it.startMs }

    fun ensureSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
            device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
            tier_hours INTEGER NOT NULL CHECK(tier_hours IN (1, 3, 24)),
            bucket_start_ms INTEGER NOT NULL, bucket_end_ms INTEGER NOT NULL CHECK(bucket_end_ms > bucket_start_ms),
            value_count INTEGER NOT NULL CHECK(value_count > 0), value_sum REAL NOT NULL,
            value_min REAL NOT NULL, value_max REAL NOT NULL CHECK(value_max >= value_min),
            first_ms INTEGER NOT NULL, last_ms INTEGER NOT NULL, last_value REAL NOT NULL,
            aggregation_version INTEGER NOT NULL, computed_at_ms INTEGER NOT NULL,
            PRIMARY KEY(device_id, metric, unit, tier_hours, bucket_start_ms)
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS ${TABLE}_by_time ON $TABLE(tier_hours, bucket_start_ms)")
    }

    /**
     * Brings the rollups up to date. A local day is (re)computed when it is complete for at least one tier and either has
     * no rollups yet, or a value of it was received after its rollups were computed, or the aggregation version changed.
     * Returns the number of recomputed days. Runs in one transaction per day; a crash leaves whole days consistent.
     */
    fun update(db: SQLiteDatabase, zone: ZoneId, nowMs: Long, cancelled: () -> Boolean = { false }): Int {
        ensureSchema(db)
        val metrics = KINDS.keys.joinToString(",") { "'$it'" }
        // newest reception per local day (values without reception time count as received at their measurement)
        val dayReceived = HashMap<Long, Long>()
        db.rawQuery("SELECT measured_at_ms, COALESCE(received_at_ms, measured_at_ms) FROM observations WHERE metric IN ($metrics)", null).use { c ->
            while (c.moveToNext()) {
                val day = bucketStart(c.getLong(0), 24, zone)
                dayReceived[day] = maxOf(dayReceived[day] ?: 0L, c.getLong(1))
            }
        }
        val dayComputed = HashMap<Long, Pair<Long, Int>>()
        db.rawQuery("SELECT bucket_start_ms, MIN(computed_at_ms), MIN(aggregation_version) FROM $TABLE WHERE tier_hours = 24 GROUP BY bucket_start_ms", null).use { c ->
            while (c.moveToNext()) dayComputed[c.getLong(0)] = c.getLong(1) to c.getInt(2)
        }
        val today = bucketStart(nowMs, 24, zone)
        var done = 0
        for ((day, received) in dayReceived.entries.sortedBy { it.key }) {
            if (cancelled()) break
            val computed = dayComputed[day]
            // today is only partly complete: its finished 1 h / 3 h buckets are refreshed on every run
            val stale = day == today || computed == null || computed.first < received || computed.second != AGGREGATION_VERSION
            if (!stale) continue
            recomputeDay(db, day, zone, nowMs); done++
        }
        return done
    }

    private fun recomputeDay(db: SQLiteDatabase, dayStart: Long, zone: ZoneId, nowMs: Long) {
        val dayEnd = bucketEnd(dayStart, 24, zone)
        val metrics = KINDS.keys.joinToString(",") { "'$it'" }
        val series = HashMap<Triple<String, String, String>, MutableList<Value>>()
        db.rawQuery("SELECT device_id, metric, unit, measured_at_ms, value FROM observations WHERE metric IN ($metrics) AND measured_at_ms >= ? AND measured_at_ms < ?",
            arrayOf(dayStart.toString(), dayEnd.toString())).use { c ->
            while (c.moveToNext()) series.getOrPut(Triple(c.getString(0), c.getString(1), c.getString(2))) { mutableListOf() } += Value(c.getLong(3), c.getDouble(4))
        }
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM $TABLE WHERE bucket_start_ms >= ? AND bucket_start_ms < ?", arrayOf<Any>(dayStart, dayEnd))
            val insert = db.compileStatement("""INSERT INTO $TABLE (device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms,
                value_count, value_sum, value_min, value_max, first_ms, last_ms, last_value, aggregation_version, computed_at_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
            for ((key, values) in series) for (tier in TIERS_HOURS) {
                for (r in aggregate(key.first, key.second, key.third, values, tier, zone, nowMs)) {
                    insert.clearBindings()
                    insert.bindString(1, r.deviceId); insert.bindString(2, r.metric); insert.bindString(3, r.unit)
                    insert.bindLong(4, r.tierHours.toLong()); insert.bindLong(5, r.startMs); insert.bindLong(6, r.endMs)
                    insert.bindLong(7, r.count); insert.bindDouble(8, r.sum); insert.bindDouble(9, r.min); insert.bindDouble(10, r.max)
                    insert.bindLong(11, r.firstMs); insert.bindLong(12, r.lastMs); insert.bindDouble(13, r.lastValue)
                    insert.bindLong(14, AGGREGATION_VERSION.toLong()); insert.bindLong(15, nowMs)
                    insert.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /**
     * #810 step 4 check: recomputes every stored rollup from the raw values and returns the buckets that differ (must be
     * empty before any raw value may be deleted). Count, min, max, last value exact; sum within 1e-6 relative.
     */
    fun verify(db: SQLiteDatabase, zone: ZoneId): List<String> {
        val bad = mutableListOf<String>()
        db.rawQuery("""SELECT device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms, value_count, value_sum, value_min, value_max, last_value
                       FROM $TABLE""", null).use { c ->
            while (c.moveToNext()) {
                val raw = db.rawQuery("""SELECT COUNT(*), TOTAL(value), MIN(value), MAX(value),
                        (SELECT value FROM observations WHERE device_id=?1 AND metric=?2 AND unit=?3 AND measured_at_ms>=?4 AND measured_at_ms<?5 ORDER BY measured_at_ms DESC LIMIT 1)
                        FROM observations WHERE device_id=?1 AND metric=?2 AND unit=?3 AND measured_at_ms>=?4 AND measured_at_ms<?5""",
                    arrayOf(c.getString(0), c.getString(1), c.getString(2), c.getLong(4).toString(), c.getLong(5).toString())).use { r ->
                    r.moveToFirst(); listOf(r.getLong(0).toDouble(), r.getDouble(1), r.getDouble(2), r.getDouble(3), r.getDouble(4))
                }
                val sum = c.getDouble(7)
                val ok = raw[0] == c.getLong(6).toDouble() && raw[2] == c.getDouble(8) && raw[3] == c.getDouble(9) && raw[4] == c.getDouble(10) &&
                    kotlin.math.abs(raw[1] - sum) <= 1e-6 * maxOf(1.0, kotlin.math.abs(sum))
                if (!ok) bad += "${c.getString(1)}/${c.getInt(3)}h@${c.getLong(4)}"
            }
        }
        return bad
    }
}

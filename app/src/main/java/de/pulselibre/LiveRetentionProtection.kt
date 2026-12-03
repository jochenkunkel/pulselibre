package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/** Conservative local-day protection for live readings that can belong to a saved activity. */
internal object LiveRetentionProtection {
    data class Status(val atMs: Long, val code: Int)

    /** Status notifications describe activity state, not a precise activity start/end timestamp. */
    fun intervals(statuses: List<Status>): List<Pair<Long, Long>> {
        val result = mutableListOf<Pair<Long, Long>>()
        var start: Long? = null
        for (status in statuses.sortedBy { it.atMs }) {
            val active = status.code != BandActivityStore.NONE && status.code != BandActivityStore.READY
            if (active && start == null) start = status.atMs
            if (!active && start != null) {
                if (status.atMs > start) result += start to status.atMs
                start = null
            }
        }
        start?.let { result += it to Long.MAX_VALUE }
        return result
    }

    /** A status history protects an activity only while the latest report still says it is running. */
    internal fun currentStatusInterval(statuses: List<Status>, nowMs: Long): Pair<Long, Long>? {
        val ordered = statuses.sortedBy { it.atMs }
        val latest = ordered.lastOrNull() ?: return null
        if (!BandActivityStore.isActive(latest.code, latest.atMs, nowMs)) return null
        return intervals(ordered).lastOrNull { it.second == Long.MAX_VALUE }
    }

    /**
     * The old live cutoff is a contiguous prefix. Stop it before the first protected local calendar day. If an
     * activity is discovered inside an already-thinned prefix, fail closed and do not advance the cutoff further.
     */
    fun safeCutoff(
        previousCutoffMs: Long,
        proposedCutoffMs: Long,
        zone: ZoneId,
        intervals: List<Pair<Long, Long>>
    ): Long {
        if (proposedCutoffMs <= previousCutoffMs) return previousCutoffMs
        var safe = proposedCutoffMs
        for ((startMs, endMs) in intervals) {
            if (endMs <= startMs || startMs >= proposedCutoffMs) continue
            // A completed session wholly before the existing prefix has no live raw rows left to protect and must not
            // permanently stall retention of later, unrelated readings.
            if (endMs <= previousCutoffMs) continue
            val protectedDay = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate()
                .atStartOfDay(zone).toInstant().toEpochMilli()
            if (protectedDay < previousCutoffMs) return previousCutoffMs
            safe = minOf(safe, protectedDay)
        }
        return safe.coerceAtLeast(previousCutoffMs)
    }

    /** FIT activity sessions, observed state transitions, and phone GPS sessions all protect overlapping days. */
    fun fromDatabase(
        db: SQLiteDatabase,
        gpsIntervals: List<Pair<Long, Long>>,
        zone: ZoneId,
        nowMs: Long = System.currentTimeMillis()
    ): List<Pair<Long, Long>> {
        val result = gpsIntervals.toMutableList()
        db.rawQuery("SELECT measured_at_ms, value FROM observations WHERE metric='activity_duration'", null).use { c ->
            while (c.moveToNext()) {
                val start = c.getLong(0)
                val duration = c.getDouble(1)
                if (!duration.isFinite() || duration <= 0.0) continue
                val durationMs = (duration * 1000.0).toLong().coerceAtLeast(1L)
                val end = if (start > Long.MAX_VALUE - durationMs) Long.MAX_VALUE else start + durationMs
                // FIT session timestamps use the band clock. Protect adjacent phone-local days around the interval
                // to cover clock offsets and sessions that cross a date boundary.
                val first = Instant.ofEpochMilli(start).atZone(zone).toLocalDate().minusDays(1)
                    .atStartOfDay(zone).toInstant().toEpochMilli()
                val after = Instant.ofEpochMilli(end).atZone(zone).toLocalDate().plusDays(1)
                    .atStartOfDay(zone).toInstant().toEpochMilli()
                result += first to after
            }
        }
        val statuses = db.rawQuery("SELECT received_at_utc, payload_json FROM events WHERE kind='band_activity' ORDER BY received_at_utc, id", null)
            .use { c -> buildList {
                while (c.moveToNext()) {
                    val at = runCatching { Instant.parse(c.getString(0)).toEpochMilli() }.getOrNull()
                    if (at == null) {
                        result += 0L to Long.MAX_VALUE
                        continue
                    }
                    val code = runCatching { JSONObject(c.getString(1)).optInt("code", Int.MIN_VALUE) }.getOrNull()
                    add(Status(at, code ?: Int.MIN_VALUE))
                }
            } }
        currentStatusInterval(statuses, nowMs)?.let(result::add)
        return result
    }

    /** A source event can be removed only when every stored field has a corresponding live rollup. */
    fun allEventsRepresentableBefore(db: SQLiteDatabase, cutoffMs: Long): Boolean {
        val missingTime = db.rawQuery("SELECT 1 FROM events WHERE kind='reading' AND dashboard_time IS NULL LIMIT 1", null)
            .use { it.moveToFirst() }
        if (missingTime) return false
        val cutoff = CirqaDatabase.timeKey(Instant.ofEpochMilli(cutoffMs))
        db.rawQuery("SELECT id, payload_json, dashboard_time FROM events WHERE kind='reading' AND dashboard_time < ? ORDER BY id",
            arrayOf(cutoff)).use { c ->
            while (c.moveToNext()) {
                val item = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: return false
                if (item.optInt("schema") != 1 || item.optString("type") != "reading") return false
                val received = runCatching { Instant.parse(item.getString("received_at_utc")) }.getOrNull() ?: return false
                if (CirqaDatabase.timeKey(received) != c.getString(2)) return false
                val service = item.optInt("service", -1)
                val fields = LiveReadingFields.FIELDS[service] ?: return false
                val allowed = setOf("schema", "type", "received_at_utc", "service") + fields.map { it.first }
                val keys = item.keys().asSequence().toSet()
                if (keys.any { it !in allowed }) return false
                val rows = LiveReadingFields.rows(c.getLong(0), item)
                if (rows.isEmpty() || rows.any { it.metric !in LiveRollups.KINDS || !it.value.isFinite() }) return false
                if (fields.any { (key, _) ->
                        if (!item.has(key) || item.isNull(key)) key != "resting_bpm"
                        else {
                            val measurement = DashboardMeasurement.entries.firstOrNull { it.key == key } ?: return false
                            val rawValue = item.opt(key) as? Number
                            rawValue == null || !rawValue.toDouble().isFinite() || measurement.value(item) == null ||
                                rows.none { it.metric == key }
                        }
                    }) return false
            }
        }
        return true
    }
}

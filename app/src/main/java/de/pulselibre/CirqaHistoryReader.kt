package de.pulselibre

import android.content.Context
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/** Compact primitive store; 30 days of 1 Hz readings stay far below the memory of boxed objects. */
internal class HistoryPointStore {
    private var times = LongArray(4096)
    private var values = IntArray(4096)
    var size = 0
        private set

    fun add(epochMillis: Long, value: Int) {
        if (size == times.size) { times = times.copyOf(size * 2); values = values.copyOf(size * 2) }
        times[size] = epochMillis; values[size] = value; size++
    }

    fun slice(startMs: Long, endMs: Long): List<HistoryPoint> {
        val out = ArrayList<HistoryPoint>()
        for (i in 0 until size) if (times[i] in startMs..endMs) out.add(HistoryPoint(Instant.ofEpochMilli(times[i]), values[i]))
        // Chronological order (stable: equal times keep insertion order); skip sorting when already ordered.
        for (i in 1 until out.size) if (out[i].receivedAt < out[i - 1].receivedAt) return out.sortedBy { it.receivedAt }
        return out
    }

    fun pruneBefore(cutoffMs: Long) {
        var keep = 0
        for (i in 0 until size) if (times[i] >= cutoffMs) { times[keep] = times[i]; values[keep] = values[i]; keep++ }
        size = keep
    }

    fun clear() { size = 0 }
}

/**
 * Process-wide cache of the last 30 days (#79): one indexed read, then only new events are appended.
 * All ranges are slices of it, so switching 24 h / 7 d / 30 d does not touch SQLite again.
 */
internal object HistoryDataCache {
    val HORIZON: Duration = Duration.ofDays(30)
    private val pulse = HistoryPointStore()
    private val oxygen = HistoryPointStore()
    private var lastEventId = 0L
    private var loadedAtMs = 0L
    private var lastPruneMs = 0L
    private var cachedPath: String? = null

    @Synchronized fun invalidate() { pulse.clear(); oxygen.clear(); lastEventId = 0L; loadedAtMs = 0L }

    /** [now] drives the cache (horizon, new events); the window itself ends at [windowEnd] (earlier for navigation). */
    @Synchronized fun snapshot(context: Context, range: HistoryRange, now: Instant, windowEnd: Instant = now): HistorySnapshot {
        try { sync(context, now) } catch (e: Exception) { invalidate(); throw e }
        val start = range.startAt(windowEnd)
        // FIT history (band measurement time) is read separately and kept apart from the reception-time series (#334).
        var fitFailed = false
        val fit = try { FitHistoryReader(context).read(start, windowEnd) } catch (_: Exception) { fitFailed = true; null }
        // One table for live, imported and band data (derived `unified_measurements`, refreshed incrementally).
        var series: Map<String, List<HistoryPoint>>? = null
        var compactedBefore: Instant? = null
        val allData = try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val unified = UnifiedMeasurements(db.writableDatabase)
                unified.refresh()
                // #763: one query for all chart measures, same connection as the summary.
                // #810 step 5: the thinned period is shown from the rollups (mean per bucket, at the bucket middle)
                val compacted = ObservationRollups.forDisplay(db.readableDatabase, start.toEpochMilli(), windowEnd.toEpochMilli())
                    .filter { it.metric in HistoryMetricCatalog.ALL_METRICS && ObservationRollups.KINDS[it.metric] == ObservationRollups.Kind.GAUGE }
                    .map { Triple(it.metric, (it.startMs + it.endMs) / 2, it.mean) }
                // #810 L2: thinned live readings (pulse, SpO₂ …) likewise from the live rollups
                val compactedLive = LiveRollups.forDisplay(db.readableDatabase, start.toEpochMilli(), windowEnd.toEpochMilli())
                    .filter { it.metric in HistoryMetricCatalog.ALL_METRICS && LiveRollups.KINDS[it.metric] == LiveRollups.Kind.GAUGE }
                    .map { Triple(it.metric, (it.startMs + it.endMs) / 2, it.mean) }
                compactedBefore = maxOf(ObservationRollups.rawCutoff(db.readableDatabase), LiveRollups.liveCutoff(db.readableDatabase))
                    .takeIf { it > start.toEpochMilli() }?.let { Instant.ofEpochMilli(it) }
                series = HistoryMetricCatalog.group((compacted + compactedLive + unified.seriesRows(HistoryMetricCatalog.ALL_METRICS, start.toEpochMilli(), windowEnd.toEpochMilli()))
                    .sortedBy { it.second })
                val offset = java.time.ZoneId.systemDefault().rules.getOffset(windowEnd).totalSeconds * 1000L
                unified.dailySummary(start.toEpochMilli(), windowEnd.toEpochMilli(), offset)
            }
        } catch (_: Exception) { series = null; emptyList() }
        return HistorySnapshot(range, start, windowEnd,
            pulse.slice(start.toEpochMilli(), windowEnd.toEpochMilli()),
            oxygen.slice(start.toEpochMilli(), windowEnd.toEpochMilli()),
            fit?.points.orEmpty(), fit?.available ?: false, fitFailed, fit?.newest, fit?.kinds.orEmpty(), fit?.duplicates ?: 0, allData, series,
            compactedBefore)
    }

    private fun sync(context: Context, now: Instant) {
        val path = context.getDatabasePath("cirqa_measurements.db").absolutePath
        if (path != cachedPath) { invalidate(); cachedPath = path }
        CirqaDatabase(context).use { db ->
            val readable = db.readableDatabase
            val maxId = readable.rawQuery("SELECT COALESCE(MAX(id), 0) FROM events", null).use { it.moveToFirst(); it.getLong(0) }
            if (maxId < lastEventId) invalidate() // database was reset or replaced
            val sql: String
            val args: Array<String>
            if (loadedAtMs == 0L) {
                val from = CirqaDatabase.timeKey(now - HORIZON)
                sql = """SELECT id, payload_json FROM events WHERE kind = 'reading' AND service IN (6, 19)
                    AND dashboard_time >= ? AND id <= ?"""
                args = arrayOf(from, maxId.toString())
            } else {
                sql = "SELECT id, payload_json FROM events WHERE kind = 'reading' AND service IN (6, 19) AND id > ? AND id <= ?"
                args = arrayOf(lastEventId.toString(), maxId.toString())
            }
            val cutoff = (now - HORIZON).toEpochMilli()
            val nowMs = now.toEpochMilli()
            readable.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) {
                    val item = try { JSONObject(c.getString(1)) } catch (_: Exception) { continue }
                    if (item.optString("type") != "reading" || item.optInt("schema") != 1) continue
                    val t = try { Instant.parse(item.getString("received_at_utc")).toEpochMilli() } catch (_: Exception) { continue }
                    if (t < cutoff || t > nowMs + 1000) continue
                    when (item.optInt("service", -1)) {
                        6 -> item.optLong("bpm", Long.MIN_VALUE).takeIf { it in 1..240 }?.let { pulse.add(t, it.toInt()) }
                        19 -> item.optLong("spo2_percent", Long.MIN_VALUE).takeIf { it in 1..100 }?.let { oxygen.add(t, it.toInt()) }
                    }
                }
            }
            lastEventId = maxId
            loadedAtMs = nowMs
            if (nowMs - lastPruneMs > 600_000L) { pulse.pruneBefore(cutoff); oxygen.pruneBefore(cutoff); lastPruneMs = nowMs }
        }
    }
}

/** Read-only, time-bounded projection of stored CIRQA heart-rate and SpO₂ readings (served from [HistoryDataCache]). */
class CirqaHistoryReader(private val context: Context) {
    fun read(range: HistoryRange, now: Instant = Instant.now(), offset: Int = 0): HistorySnapshot =
        HistoryDataCache.snapshot(context, range, now, range.windowEnd(now, offset.coerceIn(0, range.maxOffset())))
}

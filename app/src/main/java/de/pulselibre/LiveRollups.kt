package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import de.pulselibre.datenaggregation.AggregationMetricPolicy
import de.pulselibre.datenaggregation.MetricKind
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.Retention
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * #810 L1 (owner 30.11.2026): rollups (1 h / 3 h / day) of the live readings – additive, nothing is deleted.
 *
 * Source: `unified_measurements` origin `live` (projected from `events` by [UnifiedMeasurements]). Own table
 * `live_rollups` with the layout of `observation_rollups`, so FIT rollups, their verification and thinning stay
 * untouched; band and live are never mixed (no double counting). Derived and recomputable while the events exist.
 *
 * - Gauges (pulse, SpO₂, stress, breathing, body battery): count/sum/min/max/last.
 * - Counters (steps, kcal, intensity minutes): the band reports cumulative day values – last value per bucket, never a
 *   sum of counter readings.
 * - RR intervals (owner decision a): not averaged; per 5-min window RMSSD and SDNN ([hrv]) become the gauge series
 *   `hrv_rmssd_live` / `hrv_sdnn_live` (ms), stamped at the window end, then rolled up like any gauge.
 */
object LiveRollups {
    const val TABLE = "live_rollups"
    const val AGGREGATION_VERSION = 2 // Includes goal and raw RR intervals for complete day-detail replacement.
    private const val ORIGIN = "live"

    enum class Kind { GAUGE, COUNTER }

    val KINDS: Map<String, Kind> = AggregationMetricPolicy.live.mapValues { (_, kind) ->
        when (kind) {
            MetricKind.GAUGE -> Kind.GAUGE
            MetricKind.COUNTER -> Kind.COUNTER
        }
    }
    const val RR_METRIC = "rr_ms"
    const val RMSSD = "hrv_rmssd_live"
    const val SDNN = "hrv_sdnn_live"
    const val HRV_WINDOW_MS = 5 * 60_000L
    /** Fewer valid successive intervals in a window give no HRV value (too little evidence). */
    const val HRV_MIN_INTERVALS = 30

    data class Hrv(val endMs: Long, val rmssd: Double, val sdnn: Double, val intervals: Int)

    /**
     * Pure HRV per fixed 5-min window: RR outside 300–2000 ms is dropped; a successive difference above 20 % of the
     * previous interval is treated as artefact (the pair is skipped, not interpolated). Windows with fewer than
     * [HRV_MIN_INTERVALS] valid intervals are left out.
     */
    fun hrv(rr: List<Pair<Long, Double>>): List<Hrv> =
        rr.filter { it.second.isFinite() && it.second in 300.0..2000.0 }.sortedBy { it.first }
            .groupBy { it.first - Math.floorMod(it.first, HRV_WINDOW_MS) }
            .mapNotNull { (start, w) ->
                val values = w.map { it.second }
                if (values.size < HRV_MIN_INTERVALS) return@mapNotNull null
                val diffs = values.zipWithNext().filter { (a, b) -> abs(b - a) <= 0.2 * a }.map { (a, b) -> b - a }
                if (diffs.size < HRV_MIN_INTERVALS - 1) return@mapNotNull null
                val rmssd = sqrt(diffs.sumOf { it * it } / diffs.size)
                val mean = values.average()
                val sdnn = sqrt(values.sumOf { (it - mean) * (it - mean) } / (values.size - 1))
                Hrv(start + HRV_WINDOW_MS, rmssd, sdnn, values.size)
            }

    /** Series of one local day, keyed by (metric, unit): original RR values and derived HRV remain distinct. */
    fun series(rows: List<Triple<String, String, ObservationRollups.Value>>): Map<Pair<String, String>, List<ObservationRollups.Value>> {
        val out = HashMap<Pair<String, String>, MutableList<ObservationRollups.Value>>()
        for ((metric, unit, v) in rows) if (metric in KINDS) out.getOrPut(metric to unit) { mutableListOf() } += v
        val rr = rows.filter { it.first == RR_METRIC }.map { it.third.ms to it.third.value }
        for (h in hrv(rr)) {
            out.getOrPut(RMSSD to "ms") { mutableListOf() } += ObservationRollups.Value(h.endMs, h.rmssd, "rmssd-${h.endMs}")
            out.getOrPut(SDNN to "ms") { mutableListOf() } += ObservationRollups.Value(h.endMs, h.sdnn, "sdnn-${h.endMs}")
        }
        return out
    }

    fun ensureSchema(db: SQLiteDatabase) {
        if (db.hasUserTable(TABLE) && db.hasUserIndex("${TABLE}_by_time")) return
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL, tier_hours INTEGER NOT NULL,
                bucket_start_ms INTEGER NOT NULL, bucket_end_ms INTEGER NOT NULL, value_count INTEGER NOT NULL,
                value_sum REAL NOT NULL, value_min REAL NOT NULL, value_max REAL NOT NULL, first_ms INTEGER NOT NULL,
                last_ms INTEGER NOT NULL, last_value REAL NOT NULL, aggregation_version INTEGER NOT NULL, computed_at_ms INTEGER NOT NULL,
                PRIMARY KEY(device_id, metric, unit, tier_hours, bucket_start_ms))""")
            db.execSQL("CREATE INDEX IF NOT EXISTS ${TABLE}_by_time ON $TABLE(tier_hours, bucket_start_ms)")
        }
    }

    private val sourceMetrics get() = (KINDS.keys + RR_METRIC).joinToString(",") { "'$it'" }

    /**
     * Recomputes every local day whose live values arrived after its rollups were computed (or without rollups, or with
     * another aggregation version); today is refreshed for its finished buckets. One transaction per day.
     */
    fun update(db: SQLiteDatabase, zone: ZoneId, nowMs: Long,
               tiers: Set<Int> = ObservationRollups.TIERS_HOURS.toSet(), keepMs: Map<Int, Long?> = emptyMap(),
               cancelled: () -> Boolean = { false }): Int {
        ensureSchema(db)
        require(tiers.all { it in ObservationRollups.TIERS_HOURS })
        if (tiers.isEmpty()) return 0
        val dayReceived = HashMap<Long, Long>()
        db.rawQuery("""SELECT measured_at_ms, COALESCE(received_at_ms, measured_at_ms) FROM unified_measurements
                       WHERE origin = '$ORIGIN' AND metric IN ($sourceMetrics)""", null).use { c ->
            while (c.moveToNext()) {
                val day = ObservationRollups.bucketStart(c.getLong(0), 24, zone)
                dayReceived[day] = maxOf(dayReceived[day] ?: 0L, c.getLong(1))
            }
        }
        val dayComputed = HashMap<Pair<Long, Int>, Pair<Long, Int>>()
        db.rawQuery("SELECT bucket_start_ms, tier_hours, computed_at_ms, aggregation_version FROM $TABLE", null).use { c ->
            while (c.moveToNext()) {
                val key = ObservationRollups.bucketStart(c.getLong(0), 24, zone) to c.getInt(1)
                val previous = dayComputed[key]
                dayComputed[key] = minOf(previous?.first ?: Long.MAX_VALUE, c.getLong(2)) to minOf(previous?.second ?: Int.MAX_VALUE, c.getInt(3))
            }
        }
        val today = ObservationRollups.bucketStart(nowMs, 24, zone)
        var done = 0
        for ((day, received) in dayReceived.entries.sortedBy { it.key }) {
            if (cancelled()) break
            val eligible = tiers.filter { tier -> keepMs[tier]?.let { ObservationRollups.bucketEnd(day, 24, zone) > nowMs - it } ?: true }
            val stale = eligible.filter { tier ->
                val computed = dayComputed[day to tier]
                day == today || computed == null || computed.first < received || computed.second != AGGREGATION_VERSION
            }.toSet()
            if (stale.isEmpty()) continue
            if (day < liveCutoff(db)) continue // thinned: only the rollups hold this day now
            recomputeDay(db, day, zone, nowMs, stale); done++
            if (!db.inTransaction()) TrendCache.invalidateAfterSuccessfulCommit()
        }
        return done
    }

    /** Pure: all rollups of one day from its raw live rows. */
    fun compute(rows: List<Triple<String, String, ObservationRollups.Value>>, zone: ZoneId, nowMs: Long): List<ObservationRollups.Rollup> =
        series(rows).flatMap { (key, values) ->
            ObservationRollups.TIERS_HOURS.flatMap { tier -> ObservationRollups.aggregate(LiveReadingFields.DEVICE_ID, key.first, key.second, values, tier, zone, nowMs) }
        }

    internal fun dayRows(db: SQLiteDatabase, dayStart: Long, dayEnd: Long): List<Triple<String, String, ObservationRollups.Value>> =
        db.rawQuery("""SELECT metric, unit, measured_at_ms, value, sample_id FROM unified_measurements
                       WHERE origin = '$ORIGIN' AND metric IN ($sourceMetrics) AND measured_at_ms >= ? AND measured_at_ms < ?""",
            arrayOf(dayStart.toString(), dayEnd.toString())).use { c ->
            buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), ObservationRollups.Value(c.getLong(2), c.getDouble(3), c.getString(4)))) }
        }

    /** A derived projection is not a raw replacement unless its exact event still exists. */
    internal fun hasRawEvent(db: SQLiteDatabase, metric: String, unit: String, ms: Long, value: Double, sampleId: String): Boolean {
        val eventId = sampleId.removePrefix("event-").substringBefore('-').toLongOrNull() ?: return false
        if (sampleId != "event-$eventId-$metric") return false
        return db.rawQuery("SELECT payload_json FROM events WHERE id=? AND kind='reading'", arrayOf(eventId.toString())).use { c ->
            if (!c.moveToFirst()) return@use false
            val payload = try { org.json.JSONObject(c.getString(0)) } catch (_: Exception) { return@use false }
            LiveReadingFields.rows(eventId, payload).any { row ->
                row.sampleId == sampleId && row.metric == metric && row.unit == unit && row.timeMs == ms && row.value == value
            }
        }
    }

    private fun recomputeDay(db: SQLiteDatabase, dayStart: Long, zone: ZoneId, nowMs: Long, tiers: Set<Int>) {
        val dayEnd = ObservationRollups.bucketEnd(dayStart, 24, zone)
        val rollups = compute(dayRows(db, dayStart, dayEnd), zone, nowMs).filter { it.tierHours in tiers }
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
        db.beginTransaction()
        try {
            val insert = db.compileStatement("""INSERT OR REPLACE INTO $TABLE (device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms,
                value_count, value_sum, value_min, value_max, first_ms, last_ms, last_value, aggregation_version, computed_at_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
            for (r in rollups) {
                // A schema/version refresh recomputes from complete raw inputs. Remove only the stale exact bucket in
                // this transaction so the overlap guard below does not preserve the old version forever.
                db.delete(TABLE, "device_id=? AND metric=? AND unit=? AND tier_hours=? AND bucket_start_ms=? AND aggregation_version<?",
                    arrayOf(r.deviceId, r.metric, r.unit, r.tierHours.toString(), r.startMs.toString(), AGGREGATION_VERSION.toString()))
                if (!ObservationRollups.mayReplace(db, TABLE, r)) continue
                insert.clearBindings()
                insert.bindString(1, r.deviceId); insert.bindString(2, r.metric); insert.bindString(3, r.unit)
                insert.bindLong(4, r.tierHours.toLong()); insert.bindLong(5, r.startMs); insert.bindLong(6, r.endMs)
                insert.bindLong(7, r.count); insert.bindDouble(8, r.sum); insert.bindDouble(9, r.min); insert.bindDouble(10, r.max)
                insert.bindLong(11, r.firstMs); insert.bindLong(12, r.lastMs); insert.bindDouble(13, r.lastValue)
                insert.bindLong(14, AGGREGATION_VERSION.toLong()); insert.bindLong(15, nowMs)
                insert.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        }
    }

    /**
     * Check before any later thinning (L3): recomputes each stored day from the raw live rows and returns the buckets
     * that differ or are missing. Empty = the rollups faithfully represent the raw values.
     */
    fun verify(db: SQLiteDatabase, zone: ZoneId, fromMs: Long, toMs: Long, nowMs: Long): List<String> {
        ensureSchema(db)
        val bad = mutableListOf<String>()
        var day = ObservationRollups.bucketStart(fromMs, 24, zone)
        while (day < toMs) {
            val end = ObservationRollups.bucketEnd(day, 24, zone)
            val expected = compute(dayRows(db, day, end), zone, nowMs).associateBy { Triple(it.metric, it.tierHours, it.startMs) }
            val stored = HashMap<Triple<String, Int, Long>, DoubleArray>()
            db.rawQuery("""SELECT metric, tier_hours, bucket_start_ms, value_count, value_sum, value_min, value_max, last_value, first_ms, last_ms FROM $TABLE
                           WHERE bucket_start_ms >= ? AND bucket_start_ms < ?""", arrayOf(day.toString(), end.toString())).use { c ->
                while (c.moveToNext()) stored[Triple(c.getString(0), c.getInt(1), c.getLong(2))] =
                    doubleArrayOf(c.getLong(3).toDouble(), c.getDouble(4), c.getDouble(5), c.getDouble(6), c.getDouble(7),
                        c.getLong(8).toDouble(), c.getLong(9).toDouble())
            }
            for ((k, r) in expected) {
                val s = stored[k]
                val ok = s != null && s[0] == r.count.toDouble() && s[2] == r.min && s[3] == r.max && s[4] == r.lastValue &&
                    abs(s[1] - r.sum) <= 1e-6 * maxOf(1.0, abs(r.sum)) &&
                    s[5] == r.firstMs.toDouble() && s[6] == r.lastMs.toDouble()
                if (!ok) bad += "${k.first}/${k.second}h@${k.third}"
            }
            for (k in stored.keys - expected.keys) bad += "${k.first}/${k.second}h@${k.third}:orphan"
            day = end
        }
        return bad
    }

    /**
     * Read-only proof that every enabled, still-retained coarse tier is complete and
     * matches the raw live projection for [fromMs, toMs). Missing active buckets and
     * stale/extra stored buckets both block raw deletion.
     */
    fun verifyActive(db: SQLiteDatabase, zone: ZoneId, fromMs: Long, toMs: Long,
                     policy: Map<Resolution, Retention>, nowMs: Long): List<String> {
        ensureSchema(db)
        val bad = mutableListOf<String>()
        val cutoff = liveCutoff(db)
        var day = ObservationRollups.bucketStart(fromMs, 24, zone)
        while (day < toMs) {
            val dayEnd = ObservationRollups.bucketEnd(day, 24, zone)
            val active = policy.filter { (tier, rule) ->
                val keepFor = rule.keepFor
                tier in listOf(Resolution.HOUR, Resolution.THREE_HOURS, Resolution.DAY) &&
                    rule.enabled && (keepFor == null || dayEnd > nowMs - keepFor.toMillis())
            }
            if (active.isNotEmpty() && day >= cutoff) {
                val activeHours = active.keys.map { if (it == Resolution.DAY) 24 else it.minutes / 60 }.toSet()
                val expected = compute(dayRows(db, day, dayEnd), zone, minOf(dayEnd, nowMs))
                    .filter { it.tierHours in activeHours }
                    .associateBy { Triple(it.metric, it.tierHours, it.startMs) }
                val stored = HashMap<Triple<String, Int, Long>, ObservationRollups.Rollup>()
                db.rawQuery("""SELECT device_id,metric,unit,tier_hours,bucket_start_ms,bucket_end_ms,value_count,value_sum,
                    value_min,value_max,first_ms,last_ms,last_value FROM $TABLE
                    WHERE bucket_start_ms>=? AND bucket_start_ms<? ORDER BY metric,tier_hours,bucket_start_ms""",
                    arrayOf(day.toString(), dayEnd.toString())).use { c ->
                    while (c.moveToNext()) {
                        val r = ObservationRollups.Rollup(c.getString(0), c.getString(1), c.getString(2), c.getInt(3),
                            c.getLong(4), c.getLong(5), c.getLong(6), c.getDouble(7), c.getDouble(8), c.getDouble(9),
                            c.getLong(10), c.getLong(11), c.getDouble(12))
                        stored[Triple(r.metric, r.tierHours, r.startMs)] = r
                    }
                }
                for ((k, e) in expected) {
                    val s = stored[k]
                    val ok = s != null && s.endMs == e.endMs && s.count == e.count &&
                        s.min == e.min && s.max == e.max && s.lastMs == e.lastMs && s.lastValue == e.lastValue &&
                        kotlin.math.abs(s.sum - e.sum) <= 1e-6 * maxOf(1.0, kotlin.math.abs(e.sum))
                    if (!ok) bad += "${k.first}/${k.second}h@${k.third}"
                }
                val expectedKeys = expected.keys
                for (k in stored.keys) {
                    if (k.second in activeHours && k !in expectedKeys) bad += "${k.first}/${k.second}h@${k.third}:orphan"
                }
            }
            day = dayEnd
        }
        return bad
    }

    // ---- #810 L2/L3 (owner 30.11.2026): display from rollups, thinning of old live readings ----

    private const val CUTOFF_KEY = "live_cutoff_ms"

    /** Start of the oldest live reading still kept raw (0 = nothing thinned). Stored with the FIT rollup state. */
    fun liveCutoff(db: SQLiteDatabase, cancellation: android.os.CancellationSignal? = null): Long = try {
        cancellation?.throwIfCanceled()
        ObservationRollups.ensureSchema(db)
        db.rawQuery("SELECT value FROM ${ObservationRollups.STATE_TABLE} WHERE key = ?", arrayOf(CUTOFF_KEY), cancellation).use { if (it.moveToFirst()) it.getLong(0) else 0L }
    } catch (e: android.os.OperationCanceledException) { throw e } catch (_: Exception) { 0L }

    internal fun setCutoff(db: SQLiteDatabase, ms: Long) {
        ObservationRollups.ensureSchema(db)
        if (ms > 0) db.execSQL("INSERT OR REPLACE INTO ${ObservationRollups.STATE_TABLE}(key, value) VALUES(?, ?)", arrayOf<Any>(CUTOFF_KEY, ms))
        else db.execSQL("DELETE FROM ${ObservationRollups.STATE_TABLE} WHERE key = ?", arrayOf<Any>(CUTOFF_KEY))
    }

    /** Reset/restore without live rollups: the derived table and the cutoff go (recomputed from the events). */
    fun clearAll(db: SQLiteDatabase) {
        FineObservationRollups.ensureSchema(db, live = true)
        db.execSQL("DELETE FROM ${FineObservationRollups.LIVE_TABLE}")
        ensureSchema(db); db.execSQL("DELETE FROM $TABLE"); setCutoff(db, 0)
    }

    /**
     * L2: what history shows for the thinned live period [startMs, endMs) – per series the finest stored tier without
     * overlap. Only before the live cutoff; newer live data comes raw.
     */
    fun forDisplay(db: SQLiteDatabase, startMs: Long, endMs: Long, cancellation: android.os.CancellationSignal? = null): List<ObservationRollups.Rollup> {
        cancellation?.throwIfCanceled()
        val until = minOf(endMs, liveCutoff(db, cancellation))
        if (until <= startMs) return emptyList()
        ensureSchema(db)
        val rows = db.rawQuery("""SELECT device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms, value_count, value_sum,
                value_min, value_max, first_ms, last_ms, last_value FROM $TABLE WHERE bucket_end_ms > ? AND bucket_start_ms < ?
                ORDER BY tier_hours, bucket_start_ms""", arrayOf(startMs.toString(), until.toString()), cancellation).use { c ->
            buildList { while (c.moveToNext()) add(ObservationRollups.Rollup(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4),
                c.getLong(5), c.getLong(6), c.getDouble(7), c.getDouble(8), c.getDouble(9), c.getLong(10), c.getLong(11), c.getDouble(12))) } }
        return ObservationRollups.selectDisplay(rows + FineObservationRollups.displayRows(db, startMs, until, live = true, cancellation = cancellation),
            startMs, until, liveCutoff(db, cancellation))
            .also { cancellation?.throwIfCanceled() }
    }

    /**
     * L3: with a configured retention ([ObservationRollups.Retention.rawDays] > 0; default 0 = keep all) removes live
     * readings older than the start of that local day from `events` and their projection in `unified_measurements` –
     * only when every affected day has rollups, [verify] finds no difference and the projection has passed the cutoff.
     * Fine rollups older than their retention go too. Returns the number of removed reading events.
     */
    fun thin(db: SQLiteDatabase, zone: ZoneId, nowMs: Long, retention: ObservationRollups.Retention,
             protectedIntervals: List<Pair<Long, Long>>): Int =
        thinWithReport(db, zone, nowMs, retention, protectedIntervals).deletedEvents

    data class LiveRetentionReport(val deletedEvents: Int, val protectedWindows: Int, val blocker: String?)

    /**
     * @param policy complete configured tier policy; when supplied, all still-retained
     * enabled fine and coarse tiers must be complete and exact before any raw live event
     * is removed, and a permanent day tier is required. Null keeps legacy callers/tests
     * on the historical coarse verification path only.
     */
    fun thinWithReport(db: SQLiteDatabase, zone: ZoneId, nowMs: Long, retention: ObservationRollups.Retention,
                       protectedIntervals: List<Pair<Long, Long>>,
                       policy: Map<Resolution, Retention>? = null): LiveRetentionReport {
        ensureSchema(db)
        var removed = 0
        val previous = liveCutoff(db)
        if (retention.rawDays == 0) return LiveRetentionReport(0, 0, null)
        val proposedCutoff = de.pulselibre.datenaggregation.RetentionPolicy.calendarCutoffMs(nowMs, retention.rawDays, zone)
        if (proposedCutoff <= previous) return LiveRetentionReport(0, 0, null)
        val protectedWindows = protectedIntervals.count { (start, end) -> start < proposedCutoff && end > previous }
        val cutoff = LiveRetentionProtection.safeCutoff(previous, proposedCutoff, zone, protectedIntervals)
        if (cutoff <= previous) return LiveRetentionReport(0, protectedWindows, "activity-window")
        UnifiedMeasurements(db).refresh()
        val enabledHours = policy?.let { p ->
            listOf(Resolution.HOUR to 1, Resolution.THREE_HOURS to 3, Resolution.DAY to 24)
                .filter { (tier, _) -> p[tier]?.enabled == true }.map { it.second }.toSet()
        }
        val keepMs = policy?.let { p ->
            listOf(Resolution.HOUR to 1, Resolution.THREE_HOURS to 3, Resolution.DAY to 24)
                .associate { (tier, hours) -> hours to p[tier]?.keepFor?.toMillis() }
        }
        if (enabledHours != null) update(db, zone, nowMs, enabledHours, keepMs ?: emptyMap())
        else update(db, zone, nowMs)
        val cutoffKey = CirqaDatabase.timeKey(java.time.Instant.ofEpochMilli(cutoff))
        // Every reading before the cutoff must already be projected (cursor beyond its id).
        val newestOld = db.rawQuery("SELECT COALESCE(MAX(id), 0) FROM events WHERE kind = 'reading' AND dashboard_time < ?",
            arrayOf(cutoffKey)).use { it.moveToFirst(); it.getLong(0) }
        val cursor = db.rawQuery("SELECT value FROM unified_state WHERE key = 'live_event_id'", null)
            .use { if (it.moveToFirst()) it.getString(0).toLongOrNull() ?: 0L else 0L }
        val from = if (previous > 0) previous else firstLiveDay(db, zone) ?: cutoff
        val hasRange = cutoff > from
        val missingDays = if (hasRange) daysWithoutRollups(db, zone, from, cutoff) else 0
        val bad = if (!hasRange) emptyList()
            else if (policy == null) verify(db, zone, from, cutoff, nowMs)
            else verifyActive(db, zone, from, cutoff, policy, nowMs)
        val permanent = policy?.let { p ->
            p[Resolution.DAY]?.let { it.enabled && it.keepFor == null } == true
        } ?: true
        var fineBad = emptyList<String>()
        if (policy != null && hasRange) {
            for (tier in listOf(Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES)) {
                val rule = policy[tier]
                if (rule?.enabled == true) {
                    fineBad += FineObservationRollups.verifyActive(
                        db, zone, from, cutoff, cutoff, mapOf(tier to rule), nowMs, live = true
                    )
                }
            }
        }
        val representable = LiveRetentionProtection.allEventsRepresentableBefore(db, cutoff)
        var blocker = when {
            !permanent -> "no-permanent-tier"
            cursor < newestOld -> "projection-pending"
            missingDays > 0 -> "missing-rollup"
            bad.isNotEmpty() -> "rollup-verification"
            fineBad.isNotEmpty() -> "fine-rollup-coverage"
            !representable -> "unrepresentable-reading"
            else -> null
        }
        if (blocker == null) {
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
            db.beginTransaction()
            try {
                removed = db.delete("events", "kind = 'reading' AND dashboard_time < ?", arrayOf(cutoffKey))
                db.delete("unified_measurements", "origin = '$ORIGIN' AND measured_at_ms < ?", arrayOf(cutoff.toString()))
                setCutoff(db, cutoff)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            }
        }
        if (removed > 0 && !db.inTransaction()) TrendCache.invalidateAfterSuccessfulCommit()
        if (blocker == null && cutoff < proposedCutoff) blocker = "activity-window"
        // Derived expiry is performed by policy-aware verified maintenance.
        return LiveRetentionReport(removed, protectedWindows, blocker)
    }

    private fun firstLiveDay(db: SQLiteDatabase, zone: ZoneId): Long? =
        db.rawQuery("SELECT MIN(measured_at_ms) FROM unified_measurements WHERE origin = '$ORIGIN' AND metric IN ($sourceMetrics)", null)
            .use { if (it.moveToFirst() && !it.isNull(0)) ObservationRollups.bucketStart(it.getLong(0), 24, zone) else null }

    /** Days in [from, to) that have live values of a rolled-up metric but no day rollup. */
    private fun daysWithoutRollups(db: SQLiteDatabase, zone: ZoneId, from: Long, to: Long): Int {
        val days = HashSet<Long>()
        db.rawQuery("""SELECT measured_at_ms FROM unified_measurements WHERE origin = '$ORIGIN' AND metric IN (${KINDS.keys.joinToString(",") { "'$it'" }})
                       AND measured_at_ms >= ? AND measured_at_ms < ?""", arrayOf(from.toString(), to.toString())).use { c ->
            while (c.moveToNext()) days += ObservationRollups.bucketStart(c.getLong(0), 24, zone)
        }
        val have = HashSet<Long>()
        db.rawQuery("SELECT DISTINCT bucket_start_ms FROM $TABLE WHERE tier_hours = 24 AND bucket_start_ms >= ? AND bucket_start_ms < ?",
            arrayOf(from.toString(), to.toString())).use { c -> while (c.moveToNext()) have += c.getLong(0) }
        return (days - have).size
    }
}

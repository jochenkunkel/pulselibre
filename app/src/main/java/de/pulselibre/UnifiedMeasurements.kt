package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import kotlin.concurrent.withLock
import org.json.JSONObject
import java.time.Instant


/** Live reading services and the numeric fields that count as measurements (shared with the CSV export). */
object LiveReadingFields {
    val FIELDS: Map<Int, List<Pair<String, String>>> = mapOf(
        6 to listOf("bpm" to "bpm", "resting_bpm" to "bpm"),
        7 to listOf("steps" to "steps", "goal" to "steps"),
        8 to listOf("total" to "kcal", "active" to "kcal"),
        10 to listOf("moderate" to "min", "vigorous" to "min"),
        12 to listOf("rr_ms" to "ms"),
        13 to listOf("stress" to "device_scale"),
        19 to listOf("spo2_percent" to "%"),
        20 to listOf("body_battery" to "device_scale"),
        21 to listOf("breaths_per_min" to "breaths/min")
    )
    const val DEVICE_ID = "CIRQA"

    data class Row(val metric: String, val value: Double, val unit: String, val timeMs: Long, val sampleId: String)

    fun isReading(item: JSONObject): Boolean = item.optInt("schema") == 1 && item.optString("type") == "reading"

    fun receivedAtMs(item: JSONObject): Long? =
        try { Instant.parse(item.getString("received_at_utc")).toEpochMilli() } catch (_: Exception) { null }

    /** True for a reading whose reception time cannot be parsed (counted as unreadable, A6-8). */
    fun hasUnreadableTime(item: JSONObject): Boolean =
        isReading(item) && receivedAtMs(item) == null

    /** Pure mapping of one stored reading event to measurement rows; unreadable or foreign items give an empty list. */
    fun rows(eventId: Long, item: JSONObject): List<Row> {
        if (!isReading(item)) return emptyList()
        val time = receivedAtMs(item) ?: return emptyList()
        return rows(eventId, item, time)
    }

    /** Same mapping when the caller already parsed the event timestamp. */
    fun rows(eventId: Long, item: JSONObject, time: Long): List<Row> {
        if (!isReading(item)) return emptyList()
        if (time < 0) return emptyList()
        return FIELDS[item.optInt("service", -1)].orEmpty().mapNotNull { (key, unit) ->
            if (!item.has(key) || item.isNull(key)) return@mapNotNull null
            val value = (item.opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: return@mapNotNull null
            Row(key, value, unit, time, "event-$eventId-$key")
        }
    }
}

/** One aggregated line of the Verlauf "Alle Daten" table. */
data class UnifiedDaySummary(
    val dayIndex: Long, val origin: MeasurementOrigin, val metric: String, val unit: String,
    /** Number of VALID values; invalid sentinels (see [UnifiedMeasurements.INVALID_SQL]) are not part of min/mean/max. */
    val count: Int, val minimum: Double, val mean: Double, val maximum: Double,
    /** Values stored for this metric that are not measurements (e.g. heart rate 0, negative respiration/stress codes). */
    val invalid: Int = 0,
    /** FIT timestamp provenance counts; zero for non-FIT rows. */
    val timestampOrigins: FitTimestampOriginCounts = FitTimestampOriginCounts()
)

data class FitTimestampOriginCounts(
    val direct: Int = 0,
    val reconstructedTs16: Int = 0,
    val reconstructedCompressed: Int = 0,
    val unknown: Int = 0
)

/**
 * Single place to read every measurement: live readings and imported/band history side by side in one table of
 * the same SQLite file (`unified_measurements`). It is DERIVED data: rebuildable from `events`, `observations` and
 * the active FIT generations, never a source of truth, therefore not part of backups and safe to drop.
 *
 * Origins are kept apart on purpose: the band's clock and the phone's clock are different time bases and values
 * are never merged or interpolated across origins.
 */
class UnifiedMeasurements(private val db: SQLiteDatabase, private val cancellation: android.os.CancellationSignal? = null) {
    private fun query(sql: String, args: Array<String>?): android.database.Cursor = db.rawQuery(sql, args, cancellation)
    companion object {
        /** Runs [block]; a busy/locked database is skipped (false) instead of thrown. Other errors propagate. */
        fun bestEffort(isBusy: (Throwable) -> Boolean = ::isSqliteBusy, block: () -> Unit): Boolean =
            try { block(); true } catch (e: Exception) { if (isBusy(e)) false else throw e }

        /**
         * Runs [block] again while another connection holds the database lock (e.g. a running history download), up to
         * [attempts] times; any other error, or a lock that outlasts every attempt, is thrown to the caller.
         */
        fun <T> retryWhileBusy(attempts: Int = 10, delayMs: Long = 3_000L, isBusy: (Throwable) -> Boolean = ::isSqliteBusy,
                               sleep: (Long) -> Unit = Thread::sleep, block: () -> T): T {
            var attempt = 1
            while (true) {
                try { return block() } catch (e: Exception) {
                    if (!isBusy(e) || attempt >= attempts) throw e
                }
                attempt++
                sleep(delayMs)
            }
        }

        fun isSqliteBusy(e: Throwable): Boolean =
            e is android.database.sqlite.SQLiteDatabaseLockedException || e is android.database.sqlite.SQLiteTableLockedException ||
                (e.cause?.let(::isSqliteBusy) ?: false)

        /**
         * Stored values that are NOT measurements and must never be shown as normal values: heart rate 0 and the
         * negative Garmin status codes of respiration (-100 off wrist, -200 large motion, -300 invalid) and stress
         * (meaning not yet established). Only these documented cases are excluded; no quality thresholds are invented.
         */
        const val VALID_SQL = "NOT ((u.metric IN ('bpm', 'resting_bpm', 'heart_rate') AND u.value <= 0) OR (u.metric IN ('breaths_per_min', 'stress') AND u.value < 0))"

        /** Layout version of the derived table, kept in `unified_state` under [SCHEMA_KEY]. */
        const val SCHEMA_VERSION = "5"
        private const val SCHEMA_KEY = "schema"
        private const val LIVE_REFRESH_BATCH_SIZE = 2_000

        /**
         * One-time repair marker for projections written before the retention/cascade fix. Existing databases whose
         * signature was already advanced while stale rows remained are rebuilt once on the next refresh. The marker
         * is written in the same transaction as the new projection and signature.
         */
        private const val PROJECTION_REPAIR_KEY = "projection_repair_v1"
        private const val PROJECTION_REPAIR_VERSION = "1"

        /**
         * One refresh at a time per process. Several screens refresh from their own threads and connections; run in
         * parallel they parsed the same events several times and raced on the shared cursor in `unified_state`.
         */
        private val REFRESH_LOCK = java.util.concurrent.locks.ReentrantLock()
        /** #875: start (elapsed ms) of the refresh now holding [REFRESH_LOCK], 0 when none; diagnostics only. */
        @Volatile private var refreshSinceMs = 0L

        /** #875: how long a refresh has been running, or null; names a concurrent writer in a SQLITE_BUSY report. */
        fun runningRefreshMs(nowMs: Long = android.os.SystemClock.elapsedRealtime()): Long? =
            refreshSinceMs.takeIf { it > 0 }?.let { nowMs - it }

        /**
         * Empties the derived table and its cursors in [schema] (inside the caller's transaction), e.g. when every
         * source row is replaced. Safe when the table was never created.
         */
        // No REFRESH_LOCK here: the caller holds a write transaction, and taking the lock inside it could wait on a
        // refresh that itself waits for that transaction. SQLite serializes the two writers anyway.
        /**
         * Runs [block] while no refresh of this process runs. Take it BEFORE opening a write transaction (the order
         * refresh uses), never inside one. An activity deletion competing with a minutes-long rebuild on another
         * connection gave up with SQLITE_BUSY on the S10 (05.12.); serialized, it simply waits.
         */
        fun <T> exclusiveOfRefresh(block: () -> T): T = REFRESH_LOCK.withLock { block() }

        /**
         * After source rows of FIT origin were removed: let the next refresh rebuild only the historical origins.
         * Live rows and their cursor stay; they do not depend on FIT sources (clearing them re-parsed every event).
         */
        fun invalidateHistorical(db: SQLiteDatabase) {
            val exists = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'unified_state'", null)
                .use { it.moveToFirst() }
            if (exists) db.execSQL(
                "DELETE FROM unified_state WHERE key IN ('historical_signature', 'historical_signature_v2', '$PROJECTION_REPAIR_KEY')"
            )
        }

        fun clearDerived(db: SQLiteDatabase, schema: String = "main") {
            val exists = { name: String -> db.rawQuery("SELECT 1 FROM $schema.sqlite_master WHERE type = 'table' AND name = ?",
                arrayOf(name)).use { it.moveToFirst() } }
            if (exists("unified_measurements")) db.execSQL("DELETE FROM $schema.unified_measurements")
            // Keep the layout marker so the next refresh does not treat the empty table as one of build 2171.
            if (exists("unified_state")) db.execSQL("DELETE FROM $schema.unified_state WHERE key <> '$SCHEMA_KEY'")
        }
    }

    /** Read-only readiness check: avoids DDL/write-lock acquisition on every steady-state refresh. */
    private fun schemaIsCurrent(): Boolean {
        val hasState = query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'unified_state'", null)
            .use { it.moveToFirst() }
        if (!hasState) return false
        val hasTable = query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'unified_measurements'", null)
            .use { it.moveToFirst() }
        if (!hasTable) return false
        if (state(SCHEMA_KEY) != SCHEMA_VERSION) return false
        val columns = query("PRAGMA table_info(unified_measurements)", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(1)) }
        }
        if ("fit_message" !in columns || "display_duplicate" !in columns) return false
        for (index in listOf("unified_measurements_by_time", "unified_measurements_by_series")) {
            val hasIndex = query("SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?", arrayOf(index))
                .use { it.moveToFirst() }
            if (!hasIndex) return false
        }
        return true
    }

    fun ensureSchema(): Unit = REFRESH_LOCK.withLock {
        if (schemaIsCurrent()) return@withLock
        withCoordinatedSqliteWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
        db.execSQL("CREATE TABLE IF NOT EXISTS unified_state(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        val hasTable = query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'unified_measurements'", null)
            .use { it.moveToFirst() }
        val columns = if (!hasTable) emptySet() else query("PRAGMA table_info(unified_measurements)", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(1)) }
        }
        if (hasTable && state(SCHEMA_KEY) in setOf("2", "3")) {
            // Layouts 2/3 could keep stale live rows after a restore (events got new ids, the id check never fired), and
            // the S10 showed doubled live values (26.11.2026). Derived data: rebuild once completely.
            db.execSQL("DELETE FROM unified_measurements")
            db.execSQL("DELETE FROM unified_state")
        } else if (hasTable && "fit_message" in columns && state(SCHEMA_KEY) == null) {
            // Built by build 2171 (fit_message, but no schema key), which dropped the table while other threads were refreshing it: live rows may be
            // missing. It is derived data, so rebuild it once completely (serialized by REFRESH_LOCK).
            db.execSQL("DELETE FROM unified_measurements")
            db.execSQL("DELETE FROM unified_state")
        }
        // Columns added later are added in place. Live rows keep their (expensive) state; only the cheap historical
        // origins are rebuilt so band rows get the new values.
        if (hasTable && "fit_message" !in columns) db.execSQL("ALTER TABLE unified_measurements ADD COLUMN fit_message INTEGER")
        if (hasTable && "display_duplicate" !in columns)
            db.execSQL("ALTER TABLE unified_measurements ADD COLUMN display_duplicate INTEGER NOT NULL DEFAULT 0")
        if (hasTable && ("fit_message" !in columns || "display_duplicate" !in columns))
            db.execSQL("DELETE FROM unified_state WHERE key IN ('historical_signature', 'historical_signature_v2')")
        db.execSQL("""CREATE TABLE IF NOT EXISTS unified_measurements (
            origin TEXT NOT NULL CHECK(origin IN ('live', 'import', 'band')),
            device_id TEXT NOT NULL,
            metric TEXT NOT NULL,
            measured_at_ms INTEGER NOT NULL CHECK(measured_at_ms >= 0),
            value REAL NOT NULL,
            unit TEXT NOT NULL,
            sample_id TEXT NOT NULL DEFAULT '',
            received_at_ms INTEGER,
            -- FIT global message number of band values (BandRecordKind); NULL for live and import
            fit_message INTEGER,
            -- 1: the same measurement (device, metric, valid time, unit, value) is also in another FIT file and is
            -- counted there (R1). Kept and exported, but charts and daily aggregates count it once.
            display_duplicate INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(origin, device_id, metric, measured_at_ms, sample_id)
        ) WITHOUT ROWID""")
        db.execSQL("CREATE INDEX IF NOT EXISTS unified_measurements_by_time ON unified_measurements(measured_at_ms)")
        // Layout 5 (AP5 performance): per-series lookups (origin + metric [+ time]) – newest band value, band/live counts of
        // a window, exists – searched the primary key by origin only and scanned every row of that origin on each History
        // switch. Pure index, no data change; created in place on existing tables (layout 4 -> 5).
        db.execSQL("CREATE INDEX IF NOT EXISTS unified_measurements_by_series ON unified_measurements(origin, metric, measured_at_ms)")
        if (state(SCHEMA_KEY) != SCHEMA_VERSION) setState(SCHEMA_KEY, SCHEMA_VERSION)
        }
    }

    /** Brings the table up to date; cheap when nothing changed. Idempotent, safe to call often, one at a time. */
    /**
     * For read-only screens: refresh, but if another writer holds the database (rebuild or maintenance after an
     * update) skip it and read the last committed state (WAL) instead of failing the screen. On the S10 (05./06.12.)
     * the activity list and the history were unusable for 5–20 min after an update because of this.
     */
    fun refreshForRead(): Boolean = try {
        refresh()
        true
    } catch (cancelled: android.os.OperationCanceledException) {
        throw cancelled
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw interrupted
    } catch (failure: Exception) {
        if (isSqliteBusy(failure)) false else throw failure
    }

    fun refresh() {
        REFRESH_LOCK.lockInterruptibly()
        try {
            cancellation?.throwIfCanceled()
            refreshSinceMs = android.os.SystemClock.elapsedRealtime()
            try {
                ensureSchema()
                refreshLive()
                cancellation?.throwIfCanceled()
                refreshHistorical()
            } finally { refreshSinceMs = 0L }
        } finally { REFRESH_LOCK.unlock() }
    }

    private fun state(key: String): String? =
        query("SELECT value FROM unified_state WHERE key = ?", arrayOf(key)).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun setState(key: String, value: String) {
        withCoordinatedSqliteWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
            db.execSQL("INSERT OR REPLACE INTO unified_state(key, value) VALUES(?, ?)", arrayOf(key, value))
        }
    }

    private fun scalar(sql: String): Long = query(sql, null).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }

    private fun refreshLive() {
        val maxId = scalar("SELECT MAX(id) FROM events")
        var cursor = state("live_event_id")?.toLongOrNull() ?: 0L
        var unreadable = state("live_unreadable")?.toLongOrNull() ?: 0L
        // Events were replaced (restore/reset): rebuild this origin. `events.id` is AUTOINCREMENT, so after a restore or
        // a reset followed by new readings MAX(id) can exceed the old cursor; the cursor's own row is gone then.
        val cursorRowGone = cursor > 0 &&
            query("SELECT 1 FROM events WHERE id = ?", arrayOf(cursor.toString())).use { !it.moveToFirst() }
        if (maxId < cursor || cursorRowGone) {
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
                db.execSQL("DELETE FROM unified_measurements WHERE origin = 'live'")
            }
            cursor = 0L
            unreadable = 0L
        }
        val insert = db.compileStatement(
            """INSERT OR IGNORE INTO unified_measurements(origin, device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
               VALUES('live', ?, ?, ?, ?, ?, ?, ?)""")
        while (cursor < maxId) {
            cancellation?.throwIfCanceled()
            val batch = ArrayList<Pair<Long, String>>()
            query("SELECT id, payload_json FROM events WHERE kind = 'reading' AND id > ? ORDER BY id LIMIT $LIVE_REFRESH_BATCH_SIZE",
                arrayOf(cursor.toString())).use { rows -> while (rows.moveToNext()) batch += rows.getLong(0) to rows.getString(1) }
            if (batch.isEmpty()) { cursor = maxId; break }
            // JSON parsing is read-only work and belongs outside the write gate; only the row writes and the
            // cursor update need to be atomic under the fair gate.
            val parsedRows = ArrayList<LiveReadingFields.Row>()
            var batchUnreadable = 0
            for ((id, json) in batch) {
                cancellation?.throwIfCanceled()
                val item = try { JSONObject(json) } catch (_: Exception) { batchUnreadable++; continue }
                if (!LiveReadingFields.isReading(item)) continue
                val receivedAtMs = LiveReadingFields.receivedAtMs(item)
                if (receivedAtMs == null) { batchUnreadable++; continue }
                parsedRows += LiveReadingFields.rows(id, item, receivedAtMs)
            }
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
            db.beginTransaction()
            try {
                for (row in parsedRows) {
                    insert.clearBindings()
                    insert.bindString(1, LiveReadingFields.DEVICE_ID); insert.bindString(2, row.metric)
                    insert.bindLong(3, row.timeMs); insert.bindDouble(4, row.value); insert.bindString(5, row.unit)
                    insert.bindString(6, row.sampleId); insert.bindLong(7, row.timeMs)
                    insert.executeInsert()
                }
                cursor = batch.last().first
                unreadable += batchUnreadable
                setState("live_event_id", cursor.toString())
                setState("live_unreadable", unreadable.toString())
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            }
        }
        if (state("live_event_id")?.toLongOrNull() != cursor) setState("live_event_id", cursor.toString())
        if (state("live_unreadable")?.toLongOrNull() != unreadable) setState("live_unreadable", unreadable.toString())
    }

    /** Number of stored live events that could not be read (broken JSON or time); reported by the CSV export (A6-8). */
    fun unreadableLiveEvents(): Long = state("live_unreadable")?.toLongOrNull() ?: 0L

    /** Values of one origin and metric in [startMs, endMs), oldest first, at most [limit] (null = all). */
    fun points(origin: MeasurementOrigin, metric: String, startMs: Long, endMs: Long, limit: Int? = null): List<ProjectionPoint> {
        val out = ArrayList<ProjectionPoint>()
        query(
            """SELECT measured_at_ms, value, unit FROM unified_measurements
               WHERE origin = ? AND metric = ? AND measured_at_ms >= ? AND measured_at_ms < ? AND display_duplicate = 0
               ORDER BY measured_at_ms, device_id, sample_id""" + (limit?.let { " LIMIT $it" } ?: ""),
            arrayOf(origin.code, metric, startMs.toString(), endMs.toString())
        ).use { c -> while (c.moveToNext()) out += ProjectionPoint(c.getLong(0), c.getDouble(1), c.getString(2)) }
        return out
    }

    /** Newest measurement time of one origin and metric not after [notAfterMs], or null. */
    fun latest(origin: MeasurementOrigin, metric: String, notAfterMs: Long): Long? =
        query("SELECT MAX(measured_at_ms) FROM unified_measurements WHERE origin = ? AND metric = ? AND measured_at_ms <= ?",
            arrayOf(origin.code, metric, notAfterMs.toString())).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    /**
     * Band values of [metric] in [startMs, endMs) per FIT message kind, so a view can say how much of it is normal
     * all-day history and how much comes from recorded activities.
     */
    /** All rows of the given metrics in [startMs, endMs), live and band together, in one query (#763). */
    fun seriesRows(metrics: Set<String>, startMs: Long, endMs: Long): List<Triple<String, Long, Double>> {
        if (metrics.isEmpty()) return emptyList()
        val out = ArrayList<Triple<String, Long, Double>>()
        val marks = metrics.joinToString(",") { "?" }
        query(
            """SELECT metric, measured_at_ms, value FROM unified_measurements
               WHERE metric IN ($marks) AND measured_at_ms >= ? AND measured_at_ms < ? AND display_duplicate = 0
               ORDER BY measured_at_ms""",
            (metrics.toList() + listOf(startMs.toString(), endMs.toString())).toTypedArray()
        ).use { c -> while (c.moveToNext()) out.add(Triple(c.getString(0), c.getLong(1), c.getDouble(2))) }
        return out
    }

    /**
     * Exact chart statistics for one history window, grouped in SQLite by time slot and displayed integer value.
     * This keeps chart memory bounded by slots × possible values instead of materializing every raw observation.
     */
    internal fun historyChartSeries(
        startMs: Long,
        endMs: Long,
        resolution: HistoryResolution,
        additionalRows: List<HistoryChartAggregation.CountRow> = emptyList(),
        specs: List<HistoryMetricCatalog.Spec> = HistoryMetricCatalog.SPECS
    ): Map<String, HistoryChartSeries> {
        if (endMs <= startMs || specs.isEmpty()) return emptyMap()
        val spanMs = endMs - startMs
        val slotMs = resolution.duration.toMillis()
        val slotCount = ((spanMs + slotMs - 1L) / slotMs).coerceAtLeast(1L)
        val sqlSpecs = specs.filter { it.key != "resting_heart_rate" } // one value per day, added by the caller
        if (sqlSpecs.isEmpty()) return HistoryChartAggregation.build(additionalRows, java.time.Instant.ofEpochMilli(startMs),
            java.time.Instant.ofEpochMilli(endMs), resolution)
        val predicates = sqlSpecs.flatMap { spec ->
            spec.metrics.sorted().map { metric -> "(metric = ? AND value >= ? AND value <= ?)" }
        }
        // Redundant with the OR chain, but lets SQLite seek per metric instead of reading every row of the
        // window: about 3x faster for 30 days on a real 2.4M-row table, with an identical result.
        val metricList = sqlSpecs.flatMap { it.metrics.sorted() }
        val sql = """SELECT metric,
                    CASE WHEN measured_at_ms = ? THEN ?
                         ELSE CAST((measured_at_ms - ?) / ? AS INTEGER) END AS slot,
                    CAST(ROUND(value) AS INTEGER) AS displayed_value, COUNT(*)
                 FROM unified_measurements
                 WHERE metric IN (${metricList.joinToString(",") { "?" }})
                   AND measured_at_ms >= ? AND measured_at_ms < ? AND display_duplicate = 0
                   AND (${predicates.joinToString(" OR ")})
                 GROUP BY metric, slot, displayed_value
                 ORDER BY metric, slot, displayed_value"""
        val args = ArrayList<String>(4 + metricList.size + 2 + predicates.size * 3).apply {
            add(endMs.toString()); add((slotCount - 1L).toString()); add(startMs.toString()); add(slotMs.toString())
            addAll(metricList)
            add(startMs.toString()); add(endMs.toString())
            sqlSpecs.forEach { spec ->
                spec.metrics.sorted().forEach { metric ->
                    add(metric); add(spec.minValid.toString()); add(spec.maxValid.toString())
                }
            }
        }
        val counts = ArrayList<HistoryChartAggregation.CountRow>()
        query(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) counts += HistoryChartAggregation.CountRow(c.getString(0), c.getInt(1), c.getInt(2), c.getInt(3))
        }
        counts += additionalRows
        return HistoryChartAggregation.build(counts, java.time.Instant.ofEpochMilli(startMs),
            java.time.Instant.ofEpochMilli(endMs), resolution)
    }

    /** Latest valid resting-pulse row in [startMs, endMs) per local day and source (band 211/1 / live). */
    internal fun restingPulseCandidates(startMs: Long, endMs: Long, offsetMs: Long): List<RestingPulseDaily.Candidate> {
        return restingPulseCandidates(startMs, endMs, localDayExpression(startMs, endMs, java.time.ZoneOffset.ofTotalSeconds((offsetMs / 1000L).toInt())))
    }

    internal fun restingPulseCandidates(startMs: Long, endMs: Long, zone: java.time.ZoneId): List<RestingPulseDaily.Candidate> {
        if (endMs < startMs) return emptyList()
        return restingPulseCandidates(startMs, endMs, localDayExpression(startMs, endMs, zone))
    }

    private fun restingPulseCandidates(
        startMs: Long,
        endMs: Long,
        localDay: Pair<String, Array<String>>
    ): List<RestingPulseDaily.Candidate> {
        val spec = HistoryMetricCatalog.SPECS.first { it.key == "resting_heart_rate" }
        val marks = RestingPulseSources.DAY_SOURCES.joinToString(",") { "?" }
        val out = ArrayList<RestingPulseDaily.Candidate>()
        query(
            """SELECT ${localDay.first} AS day, u.metric = '${RestingPulseSources.BAND_DAY_METRIC}' AS band, MAX(u.measured_at_ms), u.value
               FROM unified_measurements u
               WHERE u.metric IN ($marks) AND u.measured_at_ms >= ? AND u.measured_at_ms < ? AND u.display_duplicate = 0
                 AND u.value >= ? AND u.value <= ?
               GROUP BY day, band""",
            (localDay.second.toList() + RestingPulseSources.DAY_SOURCES.sorted() +
                listOf(startMs.toString(), endMs.toString(), spec.minValid.toString(), spec.maxValid.toString())).toTypedArray()
        ).use { c -> while (c.moveToNext()) out += RestingPulseDaily.Candidate(c.getLong(2), c.getDouble(3), c.getInt(1) == 1) }
        return out
    }

    /** Valid rows in [startMs, endMs) for one chart metric and source, used to retain the heart-rate time-basis explanation. */
    internal fun historyMetricCount(metric: String, origin: MeasurementOrigin, startMs: Long, endMs: Long): Int {
        val spec = HistoryMetricCatalog.specFor(metric) ?: return 0
        return query(
            """SELECT COUNT(*) FROM unified_measurements
               WHERE origin = ? AND metric = ? AND measured_at_ms >= ? AND measured_at_ms < ? AND display_duplicate = 0
                 AND value >= ? AND value <= ?""",
            arrayOf(origin.code, metric, startMs.toString(), endMs.toString(), spec.minValid.toString(), spec.maxValid.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
    }

    fun bandKindCounts(metric: String, startMs: Long, endMs: Long): Map<BandRecordKind, Int> {
        val out = LinkedHashMap<BandRecordKind, Int>()
        query(
            """SELECT fit_message, COUNT(*) FROM unified_measurements
               WHERE origin = 'band' AND metric = ? AND measured_at_ms >= ? AND measured_at_ms < ? AND display_duplicate = 0
               GROUP BY fit_message""",
            arrayOf(metric, startMs.toString(), endMs.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val kind = BandRecordKind.of(if (c.isNull(0)) null else c.getInt(0))
                out[kind] = (out[kind] ?: 0) + c.getInt(1)
            }
        }
        return out
    }

    fun exists(origin: MeasurementOrigin, metric: String): Boolean =
        query("SELECT 1 FROM unified_measurements WHERE origin = ? AND metric = ? LIMIT 1", arrayOf(origin.code, metric)).use { it.moveToFirst() }

    /**
     * Band values of [metric] in [startMs, endMs) that are also in another FIT file and are therefore counted once (R1);
     * shown as a note so the smaller count is explained.
     */
    fun bandDuplicateCount(metric: String, startMs: Long, endMs: Long): Int =
        query("""SELECT COUNT(*) FROM unified_measurements WHERE origin = 'band' AND metric = ? AND measured_at_ms >= ?
                       AND measured_at_ms < ? AND display_duplicate = 1""", arrayOf(metric, startMs.toString(), endMs.toString()))
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** FIT kind counts and cross-file duplicate count from one bounded window scan. */
    fun bandSummaryCounts(metric: String, startMs: Long, endMs: Long): Pair<Map<BandRecordKind, Int>, Int> {
        val kinds = LinkedHashMap<BandRecordKind, Int>()
        var duplicates = 0
        query(
            """SELECT fit_message,
                      COUNT(CASE WHEN display_duplicate = 0 THEN 1 END),
                      COUNT(CASE WHEN display_duplicate = 1 THEN 1 END)
               FROM unified_measurements
               WHERE origin = 'band' AND metric = ? AND measured_at_ms >= ? AND measured_at_ms < ?
               GROUP BY fit_message""",
            arrayOf(metric, startMs.toString(), endMs.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val kindCount = cursor.getInt(1)
                if (kindCount > 0) {
                    val kind = BandRecordKind.of(if (cursor.isNull(0)) null else cursor.getInt(0))
                    kinds[kind] = (kinds[kind] ?: 0) + kindCount
                }
                duplicates += cursor.getInt(2)
            }
        }
        return kinds to duplicates
    }

    /**
     * Everything in [startMs, endMs) as export records, oldest first; the single source for the CSV export. Cross-file
     * duplicates are exported too: the export keeps every original row.
     */
    fun records(startMs: Long, endMs: Long): List<RawExportRecord> {
        val out = ArrayList<RawExportRecord>()
        query(
            """SELECT device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms FROM unified_measurements
               WHERE measured_at_ms >= ? AND measured_at_ms < ? ORDER BY measured_at_ms, device_id, metric, sample_id""",
            arrayOf(startMs.toString(), endMs.toString())
        ).use { c ->
            while (c.moveToNext()) out += RawExportRecord(c.getString(0), c.getString(1), c.getLong(2), c.getDouble(3),
                c.getString(4), c.getString(5).ifEmpty { null }, if (c.isNull(6)) null else c.getLong(6))
        }
        return out
    }

    private fun refreshHistorical() {
        // The active generation map is a durable dirty-source journal: a generation and its activation
        // commit atomically, and the previous map lives with the projection state. This lets a normal
        // FIT activation replace only that source's rows and duplicate decisions in its old/new ranges.
        // The generation id catches same-count decoder changes; output_count is rehashed in the same
        // transaction as retention/deletion, so checking it avoids counting each active generation's
        // observations on every ordinary history read. Older databases and legacy changes still use
        // the conservative full rebuild path.
        val active = linkedMapOf<String, ProjectionSignature.ActiveGeneration>()
        query(
            """SELECT a.source_sha256, a.generation_id, g.output_count
               FROM fit_active_generations a
               LEFT JOIN fit_decoder_generations g
                 ON g.generation_id = a.generation_id AND g.source_sha256 = a.source_sha256
               ORDER BY a.source_sha256""",
            null
        ).use { rows ->
            while (rows.moveToNext()) {
                check(!rows.isNull(2)) { "Active FIT source has no decoder-generation count: ${rows.getString(0)}" }
                active[rows.getString(0)] = ProjectionSignature.ActiveGeneration(rows.getString(1), rows.getLong(2))
            }
        }
        // Only unprovenanced observation rows feed the legacy `import` projection. Provenance row
        // counts grow during every ordinary FIT import and must not turn a source-local refresh into
        // a global rebuild.
        val legacySignature = scalar(
            """SELECT COUNT(*) FROM observations r LEFT JOIN fit_observation_provenance p ON p.sample_id=r.sample_id
               WHERE p.sample_id IS NULL"""
        ).toString()
        val signature = ProjectionSignature.encode(legacySignature, active)
        val previous = state(ProjectionSignature.STATE_KEY)
        val previousProjection = ProjectionSignature.decode(previous)
        val repairNeeded = previousProjection != null &&
            state(PROJECTION_REPAIR_KEY) != PROJECTION_REPAIR_VERSION
        if (previous == signature && !repairNeeded) return

        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
        db.beginTransaction()
        try {
            if (repairNeeded || previousProjection == null ||
                previousProjection.legacySignature != legacySignature ||
                requiresConservativeRebuild(previousProjection, active)) {
                rebuildHistoricalProjection()
            } else {
                val changed = (previousProjection.active.keys + active.keys).filter {
                    previousProjection.active[it] != active[it]
                }
                for (source in changed) {
                    cancellation?.throwIfCanceled()
                    val oldGeneration = previousProjection.active[source]?.id
                    val newGeneration = active[source]?.id
                    val range = sourceRange(source)
                    if (range != null) deleteProjectionForSource(source, oldGeneration, range)
                    if (newGeneration != null) insertActiveGeneration(source, newGeneration)
                    range?.let { refreshDuplicateFlags(it.first, it.second) }
                    cancellation?.throwIfCanceled()
                }
            }
            setState(PROJECTION_REPAIR_KEY, PROJECTION_REPAIR_VERSION)
            setState(ProjectionSignature.STATE_KEY, signature)
            cancellation?.throwIfCanceled()
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        }
    }

    /**
     * Incremental source replacement deletes old projected rows through the source's provenance and old generation
     * rows. Productive retention (FitSelectiveRetention, SleepPhaseRetention, ObservationRollups) deletes the
     * canonical observation (cascading fit_observation_provenance) and the generation rows, reducing the active
     * generation's output_count. In that case the old sample ids/times are no longer discoverable incrementally, so
     * the conservative, always-correct recovery is a full projection rebuild inside the same transaction.
     */
    private fun requiresConservativeRebuild(
        previousProjection: ProjectionSignature.Snapshot,
        active: Map<String, ProjectionSignature.ActiveGeneration>
    ): Boolean {
        for ((source, before) in previousProjection.active) {
            val after = active[source]
            if (after == before) continue
            if (after == null || after.observationCount < before.observationCount) return true
            if (before.observationCount > 0 &&
                generationRowCount(before.id) < before.observationCount) return true
        }
        return false
    }

    private fun generationRowCount(generation: String): Long =
        query("SELECT COUNT(*) FROM fit_generation_observations WHERE generation_id = ?", arrayOf(generation))
            .use { rows -> if (rows.moveToFirst()) rows.getLong(0) else 0L }

    private fun rebuildHistoricalProjection() {
        db.execSQL("DELETE FROM unified_measurements WHERE origin IN ('import', 'band')")
        cancellation?.throwIfCanceled()
        db.execSQL(
            """INSERT OR IGNORE INTO unified_measurements(origin, device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
               SELECT 'import', r.device_id, r.metric, r.measured_at_ms, r.value, r.unit, r.sample_id, r.received_at_ms
               FROM observations r LEFT JOIN fit_observation_provenance p ON p.sample_id = r.sample_id
               WHERE p.sample_id IS NULL""")
        cancellation?.throwIfCanceled()
        db.execSQL(
            """INSERT OR IGNORE INTO unified_measurements(origin, device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms, fit_message, display_duplicate)
               SELECT 'band', g.device_id, g.metric, g.measured_at_ms, g.value, g.unit, g.sample_id, g.received_at_ms, g.global_message_number,
                      CASE WHEN g.timestamp_origin <> 'UNKNOWN' AND EXISTS (
                          SELECT 1 FROM fit_generation_observations g2 JOIN fit_active_generations a2 ON a2.generation_id = g2.generation_id
                          WHERE g2.measured_at_ms = g.measured_at_ms AND g2.metric = g.metric AND g2.device_id = g.device_id
                            AND g2.unit = g.unit AND g2.value = g.value AND g2.timestamp_origin <> 'UNKNOWN'
                            AND a2.source_sha256 < a.source_sha256) THEN 1 ELSE 0 END
               FROM fit_generation_observations g JOIN fit_active_generations a ON a.generation_id = g.generation_id""")
        cancellation?.throwIfCanceled()
    }

    private fun sourceRange(source: String): Pair<Long, Long>? = query(
        """SELECT MIN(measured_at_ms), MAX(measured_at_ms) FROM (
               SELECT measured_at_ms FROM fit_observation_provenance WHERE source_sha256 = ?
               UNION ALL
               SELECT g.measured_at_ms FROM fit_generation_observations g
               WHERE g.generation_id IN (
                   SELECT generation_id FROM fit_decoder_generations WHERE source_sha256 = ?
               )
           )""",
        arrayOf(source, source)
    ).use { rows -> if (!rows.moveToFirst() || rows.isNull(0) || rows.isNull(1)) null else rows.getLong(0) to rows.getLong(1) }

    private fun deleteProjectionForSource(source: String, oldGeneration: String?, range: Pair<Long, Long>) {
        // Bound the deletion to the changed source's old/new time range through the existing time index. The
        // provenance branch removes ordinary projected rows; the old-generation branch also covers replay-only
        // sample ids that never entered observations/provenance.
        db.execSQL(
            """DELETE FROM unified_measurements INDEXED BY unified_measurements_by_time
               WHERE origin = 'band' AND measured_at_ms >= ? AND measured_at_ms <= ?
                 AND (sample_id IN (
                          SELECT sample_id FROM fit_observation_provenance WHERE source_sha256 = ?
                      ) OR sample_id IN (
                          SELECT sample_id FROM fit_generation_observations WHERE generation_id = ?
                      ))""",
            arrayOf<Any?>(range.first, range.second, source, oldGeneration)
        )
    }

    private fun insertActiveGeneration(source: String, generation: String) {
        db.execSQL(
            """INSERT OR IGNORE INTO unified_measurements(origin, device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms, fit_message, display_duplicate)
               SELECT 'band', g.device_id, g.metric, g.measured_at_ms, g.value, g.unit, g.sample_id, g.received_at_ms, g.global_message_number,
                      CASE WHEN g.timestamp_origin <> 'UNKNOWN' AND EXISTS (
                          SELECT 1 FROM fit_generation_observations g2 JOIN fit_active_generations a2 ON a2.generation_id = g2.generation_id
                          WHERE g2.measured_at_ms = g.measured_at_ms AND g2.metric = g.metric AND g2.device_id = g.device_id
                            AND g2.unit = g.unit AND g2.value = g.value AND g2.timestamp_origin <> 'UNKNOWN'
                            AND a2.source_sha256 < a.source_sha256) THEN 1 ELSE 0 END
               FROM fit_generation_observations g JOIN fit_active_generations a ON a.generation_id = g.generation_id
               WHERE a.source_sha256 = ? AND a.generation_id = ?""",
            arrayOf(source, generation)
        )
    }

    /**
     * Re-evaluates duplicate decisions in the changed source's old/new time range. The existing series/origin primary
     * key would make SQLite scan every band row for each changed source; forcing the time index bounds the work to
     * the rows in that range instead.
     */
    private fun refreshDuplicateFlags(startMs: Long, endMs: Long) {
        db.execSQL(
            """UPDATE unified_measurements AS u INDEXED BY unified_measurements_by_time
               SET display_duplicate = CASE WHEN EXISTS (
                   SELECT 1 FROM fit_observation_provenance provenance
                   JOIN fit_active_generations current ON current.source_sha256 = provenance.source_sha256
                   JOIN fit_generation_observations own ON own.generation_id = current.generation_id
                     AND own.sample_id = provenance.sample_id
                   WHERE provenance.sample_id = u.sample_id AND own.measured_at_ms = u.measured_at_ms
                     AND own.timestamp_origin <> 'UNKNOWN' AND EXISTS (
                       SELECT 1 FROM fit_generation_observations other
                       JOIN fit_active_generations competing ON competing.generation_id = other.generation_id
                       WHERE other.measured_at_ms = own.measured_at_ms AND other.metric = own.metric
                         AND other.device_id = own.device_id AND other.unit = own.unit AND other.value = own.value
                         AND other.timestamp_origin <> 'UNKNOWN' AND competing.source_sha256 < current.source_sha256
                     )
               ) THEN 1 ELSE 0 END
               WHERE u.origin = 'band' AND u.measured_at_ms >= ? AND u.measured_at_ms <= ?""",
            arrayOf(startMs, endMs)
        )
    }

    /**
     * Per local day, origin, metric and unit: count, minimum, mean and maximum in [startMs, endMs).
     * This overload applies the fixed UTC offset [offsetMs]; use the ZoneId overload when a window can cross DST.
     * Newest local day first.
     */
    fun dailySummary(startMs: Long, endMs: Long, offsetMs: Long): List<UnifiedDaySummary> {
        if (endMs < startMs) return emptyList()
        return dailySummary(startMs, endMs, Pair("(u.measured_at_ms + ?) / ${RestingPulseDaily.DAY_MS}", arrayOf(offsetMs.toString())))
    }

    /** Per actual local day, including 23/25-hour days when [zone] crosses a daylight-saving transition. */
    fun dailySummary(startMs: Long, endMs: Long, zone: java.time.ZoneId): List<UnifiedDaySummary> {
        if (endMs < startMs) return emptyList()
        return dailySummary(startMs, endMs, localDayExpression(startMs, endMs, zone))
    }

    private fun dailySummary(startMs: Long, endMs: Long, localDay: Pair<String, Array<String>>): List<UnifiedDaySummary> {
        val out = ArrayList<UnifiedDaySummary>()
        query(
            """SELECT ${localDay.first} AS day, u.origin, u.metric, u.unit,
                      COUNT(CASE WHEN $VALID_SQL THEN 1 END), SUM(CASE WHEN $VALID_SQL THEN 0 ELSE 1 END),
                      MIN(CASE WHEN $VALID_SQL THEN u.value END), AVG(CASE WHEN $VALID_SQL THEN u.value END),
                      MAX(CASE WHEN $VALID_SQL THEN u.value END),
                      SUM(CASE WHEN u.origin='band' AND g.timestamp_origin='DIRECT' THEN 1 ELSE 0 END),
                      SUM(CASE WHEN u.origin='band' AND g.timestamp_origin='RECONSTRUCTED_TS16' THEN 1 ELSE 0 END),
                      SUM(CASE WHEN u.origin='band' AND g.timestamp_origin='RECONSTRUCTED_COMPRESSED' THEN 1 ELSE 0 END),
                      SUM(CASE WHEN u.origin='band' AND (g.timestamp_origin IS NULL OR g.timestamp_origin='UNKNOWN') THEN 1 ELSE 0 END)
               FROM unified_measurements u
               LEFT JOIN fit_observation_provenance p ON u.origin='band' AND p.sample_id=u.sample_id
               LEFT JOIN fit_active_generations a ON a.source_sha256=p.source_sha256
               LEFT JOIN fit_generation_observations g ON g.generation_id=a.generation_id AND g.sample_id=u.sample_id
               WHERE u.measured_at_ms >= ? AND u.measured_at_ms < ? AND u.display_duplicate = 0
               GROUP BY day, u.origin, u.metric, u.unit ORDER BY day DESC, u.origin, u.metric""",
            (localDay.second.toList() + listOf(startMs.toString(), endMs.toString())).toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                val origin = MeasurementOrigin.entries.firstOrNull { it.code == c.getString(1) } ?: continue
                out += UnifiedDaySummary(c.getLong(0), origin, c.getString(2), c.getString(3),
                    c.getInt(4), c.getDouble(6), c.getDouble(7), c.getDouble(8), c.getInt(5),
                    FitTimestampOriginCounts(c.getInt(9), c.getInt(10), c.getInt(11), c.getInt(12)))
            }
        }
        return out
    }

    /** Build a query-time mapping from UTC milliseconds to the applicable local offset for each zone transition. */
    private fun localDayExpression(startMs: Long, endMs: Long, zone: java.time.ZoneId): Pair<String, Array<String>> {
        val start = java.time.Instant.ofEpochMilli(startMs)
        val end = java.time.Instant.ofEpochMilli(endMs)
        val rules = zone.rules
        var offset = rules.getOffset(start)
        val args = ArrayList<String>()
        val sql = StringBuilder("CASE")
        var transition = rules.nextTransition(start)
        while (transition != null && !transition.instant.isAfter(end)) {
            sql.append(" WHEN u.measured_at_ms < ? THEN (u.measured_at_ms + ?) / ${RestingPulseDaily.DAY_MS}")
            args += transition.instant.toEpochMilli().toString()
            args += (offset.totalSeconds * 1000L).toString()
            offset = transition.offsetAfter
            transition = rules.nextTransition(transition.instant)
        }
        if (args.isEmpty()) return Pair("(u.measured_at_ms + ?) / ${RestingPulseDaily.DAY_MS}",
            arrayOf((offset.totalSeconds * 1000L).toString()))
        sql.append(" ELSE (u.measured_at_ms + ?) / ${RestingPulseDaily.DAY_MS} END")
        args += (offset.totalSeconds * 1000L).toString()
        return Pair(sql.toString(), args.toTypedArray())
    }
}

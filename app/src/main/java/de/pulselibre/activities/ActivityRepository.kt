package de.pulselibre.activities

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import de.pulselibre.CirqaDatabase
import de.pulselibre.UnifiedMeasurements
import de.pulselibre.positiontracking.DatabasePositionTrackHealthReadPort
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionSession
import de.pulselibre.positiontracking.PositionTrackHealthReadRequest
import de.pulselibre.positiontracking.PositionTrackHealthSample
import de.pulselibre.positiontracking.PositionTrackStore
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import org.json.JSONObject

internal data class ActivityMigrationInfo(
    val status: String,
    val phase: String,
    val migratedBands: Int,
    val migratedTracks: Int,
    val lastError: String?
) {
    val complete: Boolean get() = status == "COMPLETE"
    val failed: Boolean get() = status == "FAILED"
    val pending: Boolean get() = status == "PENDING" || status == "RUNNING"
}

internal data class ActivityLoadResult(
    val entries: List<ActivityEntry>,
    val pointsByKey: Map<String, List<PositionPoint>>,
    val profilesByKey: Map<String, ActivityProfileSamples>,
    val incompleteKeys: Set<String>,
    val migration: ActivityMigrationInfo,
    val fromDatabase: Boolean,
    /** Applied non-destructive corrections keyed by the stable activity key (#1419). */
    val correctionsByKey: Map<String, ActivityEditWindow> = emptyMap(),
    /** True while a live-only source change is waiting for the bounded background re-verification. */
    val sourceCheckPending: Boolean = false,
    /** True when the last source freshness verification failed and only the last verified archive can be shown. */
    val sourceCheckFailed: Boolean = false
)

/** Original raw entry/points plus the effective visibility of all entries for the editor (#1419). */
internal data class ActivityEditContext(
    val originalEntry: ActivityEntry,
    val rawPoints: List<PositionPoint>,
    val effectiveEntries: List<ActivityEntry>,
    val correction: ActivityEditWindow?,
    val correctionsByKey: Map<String, ActivityEditWindow>,
)

/** Reads activity views from the separate activity database; falls back to legacy stores while migration is open. */
internal object ActivityRepository {
    fun load(context: Context): ActivityLoadResult =
        ActivityEditApplication.applyToLoad(context, loadInternal(context))

    fun loadForEditor(context: Context, key: String): ActivityEditContext? {
        val raw = loadInternal(context)
        val original = raw.entries.firstOrNull { it.key == key } ?: return null
        val effective = ActivityEditApplication.applyToLoad(context, raw)
        return ActivityEditContext(
            originalEntry = original,
            rawPoints = raw.pointsByKey[key].orEmpty(),
            effectiveEntries = effective.entries,
            correction = ActivityEditStore.get(context, key),
            correctionsByKey = effective.correctionsByKey,
        )
    }

    private fun loadInternal(context: Context): ActivityLoadResult {
        if (context.getDatabasePath(ActivityDatabase.NAME).isFile) {
            var stale = false
            var staleSignature: String? = null
            var backupRecovery = false
            try {
                ActivityDatabase(context).use { helper ->
                    val db = helper.readableDatabase
                    val info = ActivityMigration.state(db)
                    if (info.complete) {
                        val stored = db.rawQuery("SELECT legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1", null)
                            .use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
                        if (stored != null) {
                            val check = ActivityMigration.checkFreshness(context, stored)
                            when (check.state) {
                                ActivityMigration.SourceFreshness.FRESH -> return readDatabaseFrom(db, info)
                                ActivityMigration.SourceFreshness.PENDING ->
                                    return readDatabaseFrom(db, info.copy(status = "PENDING")).copy(sourceCheckPending = true)
                                ActivityMigration.SourceFreshness.FAILED ->
                                    return readDatabaseFrom(db, info.copy(status = "FAILED", lastError = check.error ?: "source_check_failed"))
                                        .copy(sourceCheckFailed = true)
                                ActivityMigration.SourceFreshness.STALE -> {
                                    stale = true
                                    staleSignature = check.signature
                                }
                            }
                        } else stale = true
                    } else if (info.lastError == ActivityMigration.BACKUP_SOURCE_CHECK_PENDING ||
                        info.lastError == ActivityMigration.BACKUP_SOURCE_CHECK_FAILED) {
                        backupRecovery = true
                    }
                }
            } catch (_: Exception) {
                try { ActivityMigration.markStale(context) } catch (_: Exception) { }
            }
            if (backupRecovery) {
                try { ActivityMigration.migrateBatch(context, 128) } catch (_: Exception) { }
                val status = ActivityMigration.status(context)
                try {
                    val stored = readDatabase(context, status)
                    if (status.complete) return stored
                    val legacy = legacyRead(context, status)
                    try { ActivityMigrationWork.enqueue(context) } catch (_: Exception) { }
                    return mergeDuringResync(stored, legacy, status)
                } catch (_: Exception) {
                    try { ActivityMigration.markStale(context) } catch (_: Exception) { }
                }
            }
            if (stale) {
                var trustedApplied = false
                try {
                    if (staleSignature != null) {
                        ActivityMigration.migrateBatchTrusted(context, 128, staleSignature)
                        trustedApplied = true
                    } else {
                        ActivityMigration.migrateBatch(context, 128)
                    }
                } catch (_: Exception) { }
                val status = ActivityMigration.status(context)
                try {
                    val stored = readDatabase(context, status)
                    if (status.complete && (trustedApplied || !ActivityMigration.isStale(context))) return stored
                    val legacy = legacyRead(context, status)
                    try { ActivityMigrationWork.enqueue(context) } catch (_: Exception) { }
                    return mergeDuringResync(stored, legacy, status)
                } catch (_: Exception) {
                    try { ActivityMigration.markStale(context) } catch (_: Exception) { }
                }
            }
        }
        val status = ActivityMigration.status(context)
        try { ActivityMigrationWork.enqueue(context) } catch (_: Exception) { }
        return legacyRead(context, status)
    }

    private fun mergeDuringResync(
        stored: ActivityLoadResult,
        legacy: ActivityLoadResult,
        migration: ActivityMigrationInfo,
    ): ActivityLoadResult {
        val legacyByKey = legacy.entries.associateBy { it.key }
        val merged = (legacy.entries + stored.entries.filter { it.key !in legacyByKey })
            .distinctBy { it.key }
            .sortedWith(compareByDescending<ActivityEntry> { it.startMs }.thenBy { it.key })
        val points = HashMap<String, List<PositionPoint>>(stored.pointsByKey)
        points.putAll(legacy.pointsByKey)
        val profiles = HashMap<String, ActivityProfileSamples>(stored.profilesByKey)
        profiles.putAll(legacy.profilesByKey)
        return ActivityLoadResult(
            entries = merged,
            pointsByKey = points,
            profilesByKey = profiles,
            incompleteKeys = stored.incompleteKeys,
            migration = migration,
            fromDatabase = true,
        )
    }

    fun rawDatabase(context: Context, block: (SQLiteDatabase) -> Unit) {
        ActivityDatabase(context).use { block(it.writableDatabase) }
    }

    private fun readDatabase(context: Context, migration: ActivityMigrationInfo): ActivityLoadResult =
        ActivityDatabase(context).use { helper -> readDatabaseFrom(helper.readableDatabase, migration) }

    private fun readDatabaseFrom(db: SQLiteDatabase, migration: ActivityMigrationInfo): ActivityLoadResult {
        val lapGroups = HashMap<String, LinkedHashMap<Triple<Long, String, String?>, LinkedHashMap<String, Double>>>()
        db.rawQuery("SELECT activity_key,at_ms,metric,value,device_id,source_sha256 FROM ${ActivityDatabase.LAPS} ORDER BY activity_key,at_ms,metric",
            null).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                val at = c.getLong(1); val device = c.getString(4)
                val sha = if (c.isNull(5)) null else c.getString(5)
                lapGroups.getOrPut(key) { LinkedHashMap() }
                    .getOrPut(Triple(at, device, sha)) { LinkedHashMap() }[c.getString(2)] = c.getDouble(3)
            }
        }
        val lapsByKey = lapGroups.mapValues { (_, groups) ->
            groups.map { (id, values) -> BandLap(id.first, values, id.second, id.third) }
        }
        val bands = ArrayList<BandSession>()
        val incomplete = HashSet<String>()
        db.rawQuery("""SELECT activity_key,legacy_key,start_ms,duration_s,end_ms,avg_hr,max_hr,calories,sport,distance_m,
            timer_s,avg_speed_mps,training_effect,moving_s,extras_json,source_device,source_record,source_sha256,
            completeness FROM ${ActivityDatabase.BAND} ORDER BY start_ms DESC, activity_key""", null).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                val extras = HashMap<String, Double>()
                runCatching { JSONObject(c.getString(14)) }.getOrNull()?.let { o ->
                    for (k in o.keys()) {
                        val v = o.optDouble(k, Double.NaN)
                        if (v.isFinite()) extras[k] = v
                    }
                }
                var session = BandSession(
                    startMs = c.getLong(2),
                    durationSeconds = c.getDouble(3),
                    avgHeartRate = c.nullableDouble(5),
                    maxHeartRate = c.nullableDouble(6),
                    calories = c.nullableDouble(7),
                    sport = if (c.isNull(8)) null else c.getInt(8),
                    distanceMeters = c.nullableDouble(9),
                    timerSeconds = c.nullableDouble(10),
                    avgSpeedMps = c.nullableDouble(11),
                    trainingEffect = c.nullableDouble(12),
                    extras = extras,
                    sourceDeviceId = c.getString(15),
                    sourceRecordId = c.getString(16),
                    movingSeconds = c.nullableDouble(13),
                )
                session = BandLaps.assign(listOf(session), lapsByKey[key].orEmpty()).single()
                bands += session
                if (c.getString(18) != "COMPLETE") incomplete += session.sessionKey
            }
        }
        val tracks = ArrayList<PositionSession>()
        val pointsByTrack = HashMap<Long, MutableList<PositionPoint>>()
        db.rawQuery("SELECT track_id,start_ms,end_ms,label FROM ${ActivityDatabase.TRACKS} ORDER BY start_ms DESC, track_id",
            null).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val session = PositionSession(id, c.getLong(1), if (c.isNull(2)) null else c.getLong(2),
                    if (c.isNull(3)) null else c.getString(3))
                tracks += session
            }
        }
        db.rawQuery("""SELECT track_id,time_ms,lat,lon,accuracy_m,provider,altitude_m,speed_mps,bearing_deg
            FROM ${ActivityDatabase.POINTS} ORDER BY track_id,time_ms,provider""", null).use { c ->
            while (c.moveToNext()) {
                pointsByTrack.getOrPut(c.getLong(0)) { mutableListOf() } += PositionPoint(
                    c.getLong(1), c.getDouble(2), c.getDouble(3),
                    c.nullableDouble(4)?.toFloat(), c.getString(5)?.takeIf { it.isNotEmpty() },
                    c.nullableDouble(6), c.nullableDouble(7)?.toFloat(), c.nullableDouble(8)?.toFloat()
                )
            }
        }
        val entries = ActivityCatalog.merge(bands, tracks, System.currentTimeMillis())
        val partialBands = incomplete.toSet()
        val resolvedIncomplete = entries.filter { entry ->
            (entry.band?.let { it.sessionKey in partialBands } == true) || entry.track?.endMs == null
        }.mapTo(HashSet()) { it.key }
        incomplete.clear()
        incomplete += resolvedIncomplete
        val pointsByKey = HashMap<String, List<PositionPoint>>()
        for (entry in entries) {
            pointsByKey[entry.key] = entry.track?.let { pointsByTrack[it.id].orEmpty() }.orEmpty()
        }
        val profiles = readProfiles(db, bands)
        return ActivityLoadResult(entries, pointsByKey, profiles, incomplete, migration, fromDatabase = true)
    }

    private fun readProfiles(db: SQLiteDatabase, bands: List<BandSession>): Map<String, ActivityProfileSamples> {
        if (bands.isEmpty()) return emptyMap()
        data class ProfileRow(val metric: String, val ms: Long, val value: Double, val origin: String)
        val byKey = HashMap<String, MutableList<ProfileRow>>()
        // Bound the profile scan to the active band keys: the archive may contain many more series rows
        // (old bands, track series) and the old unfiltered query scanned the whole index plus a temp sort.
        val keys = bands.mapTo(LinkedHashSet()) { it.sessionKey }
        for (chunk in keys.chunked(400)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                """SELECT activity_key,metric,measured_at_ms,value,origin FROM ${ActivityDatabase.SERIES}
                   WHERE metric IN ('bpm','heart_rate','spo2','spo2_percent')
                     AND activity_key IN ($placeholders)""",
                chunk.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) {
                    val value = c.getDouble(3)
                    if (value.isFinite()) byKey.getOrPut(c.getString(0)) { mutableListOf() } +=
                        ProfileRow(c.getString(1), c.getLong(2), value, c.getString(4) ?: "")
                }
            }
        }
        val heartMetrics = setOf("bpm", "heart_rate")
        val oxygenMetrics = setOf("spo2", "spo2_percent")
        fun select(rows: List<ProfileRow>, metrics: Set<String>): List<Pair<Long, Double>> {
            val unified = rows.filter { it.origin == "unified_band" && it.metric in metrics }
            val chosen = if (unified.isNotEmpty()) unified else rows.filter { it.metric in metrics }
            return chosen.map { it.ms to it.value }.distinct().sortedBy { it.first }
        }
        val result = HashMap<String, ActivityProfileSamples>()
        for (session in bands) {
            val rows = byKey[session.sessionKey].orEmpty()
            if (rows.isEmpty()) continue
            val heart = select(rows, heartMetrics)
            val oxygen = select(rows, oxygenMetrics)
            if (heart.isEmpty() && oxygen.isEmpty()) continue
            result[session.sessionKey] = ActivityProfileSamples(
                heart = ActivityMultiProfile.measurements(heart, session.startMs, session.endMs, 30.0, 240.0),
                oxygen = ActivityMultiProfile.measurements(oxygen, session.startMs, session.endMs, 1.0, 100.0),
            )
        }
        return result
    }

    private fun legacyRead(context: Context, migration: ActivityMigrationInfo): ActivityLoadResult {
        val snapshot = DatabaseActivitiesReadPort(context).read {
            ActivityHiddenStore.isHidden(context, it.preferenceKeys)
        }
        val entries: List<ActivityEntry>
        val pointsByKey = HashMap<String, List<PositionPoint>>()
        PositionTrackStore(context).use { store ->
            val tracks = store.sessions()
            entries = ActivityCatalog.merge(snapshot.sessions, tracks, System.currentTimeMillis())
            for (entry in entries) {
                pointsByKey[entry.key] = entry.track?.let { store.points(it.id) }.orEmpty()
            }
        }
        return ActivityLoadResult(
            entries = entries,
            pointsByKey = pointsByKey,
            profilesByKey = snapshot.profilesBySessionKey,
            incompleteKeys = emptySet(),
            migration = migration,
            fromDatabase = false,
        )
    }

    fun delete(context: Context, entry: ActivityEntry) {
        ActivityDatabase(context).use { helper ->
            entry.band?.let { helper.deleteActivity(it.sessionKey) }
            entry.track?.let {
                helper.deleteTrack(it.id)
                helper.deleteActivity(ActivityKeys.trackKey(entry.originalStartMs ?: it.startMs))
            }
            if (entry.band == null) helper.deleteActivity(entry.key)
        }
        ActivityEditStore.restoreOriginal(context, entry.key)
    }

    /** Synchronizes a stale complete archive in bounded steps; returns the current migration status. */
    private fun synchronizeIfStale(context: Context): ActivityMigrationInfo {
        var status = ActivityMigration.status(context)
        if (status.complete && ActivityMigration.isStale(context)) {
            try { ActivityMigration.migrateBatch(context, 128) } catch (_: Exception) { }
            status = ActivityMigration.status(context)
        }
        return status
    }

    fun positionTracks(context: Context): List<PositionSession> {
        val status = synchronizeIfStale(context)
        if (status.complete) {
            try {
                return readDatabase(context, status).entries.mapNotNull { it.track }.distinctBy { it.id }
            } catch (_: Exception) { }
        }
        return PositionTrackStore(context).use { it.sessions() }
    }

    fun points(context: Context, trackId: Long): List<PositionPoint> {
        try {
            ActivityDatabase(context).use { helper ->
                val db = helper.readableDatabase
                if (ActivityMigration.state(db).complete) {
                    val result = ArrayList<PositionPoint>()
                    db.rawQuery("""SELECT time_ms,lat,lon,accuracy_m,provider,altitude_m,speed_mps,bearing_deg
                        FROM ${ActivityDatabase.POINTS} WHERE track_id=? ORDER BY time_ms,provider""", arrayOf(trackId.toString())).use { c ->
                        while (c.moveToNext()) {
                            result += PositionPoint(c.getLong(0), c.getDouble(1), c.getDouble(2),
                                c.nullableDouble(3)?.toFloat(), c.getString(4)?.takeIf { it.isNotEmpty() },
                                c.nullableDouble(5), c.nullableDouble(6)?.toFloat(), c.nullableDouble(7)?.toFloat())
                        }
                    }
                    return result
                }
            }
        } catch (_: Exception) { }
        return PositionTrackStore(context).use { it.points(trackId) }
    }

    fun health(context: Context, request: PositionTrackHealthReadRequest): List<PositionTrackHealthSample> {
        try {
            ActivityDatabase(context).use { helper ->
                val db = helper.readableDatabase
                if (ActivityMigration.state(db).complete) {
                    val result = ArrayList<PositionTrackHealthSample>()
                    db.rawQuery("""SELECT metric,measured_at_ms,value FROM ${ActivityDatabase.SERIES}
                        WHERE metric IN ('bpm','heart_rate','spo2','spo2_percent') AND measured_at_ms>=? AND measured_at_ms<?
                        ORDER BY measured_at_ms,metric""",
                        arrayOf(request.startInclusiveMs.toString(), request.endExclusiveMs.toString())).use { c ->
                        while (c.moveToNext()) result += PositionTrackHealthSample(c.getString(0), c.getLong(1), c.getDouble(2))
                    }
                    return result
                }
            }
        } catch (_: Exception) { }
        return DatabasePositionTrackHealthReadPort(context).read(request)
    }

    /** Read-only band-session view for evaluations; null means the archive is not complete and the legacy port must be used. */
    fun bandSessions(context: Context, startMs: Long? = null, endMs: Long? = null): List<BandSession>? = try {
        val status = synchronizeIfStale(context)
        val rangeStart = startMs
        val rangeEnd = endMs
        if (!status.complete) null
        else if (rangeStart != null && rangeEnd != null) {
            // A correction may move the effective start into the requested range while the stored raw start lies
            // outside. Fetch those corrected keys too, then filter by the effective start after applying overlays.
            val extraKeys = ActivityEditStore.all(context).values
                .filter { it.startMs >= rangeStart && it.startMs < rangeEnd }
                .map { it.activityKey }
                .distinct()
            val loadAllForRange = extraKeys.size > 400
            val raw = ActivityDatabase(context).use { helper ->
                val where: String
                val args: Array<String>?
                when {
                    loadAllForRange -> { where = ""; args = null }
                    extraKeys.isEmpty() -> {
                        where = "WHERE start_ms>=? AND start_ms<?"
                        args = arrayOf(rangeStart.toString(), rangeEnd.toString())
                    }
                    else -> {
                        val placeholders = extraKeys.joinToString(",") { "?" }
                        where = "WHERE (start_ms>=? AND start_ms<?) OR activity_key IN ($placeholders)"
                        args = (listOf(rangeStart.toString(), rangeEnd.toString()) + extraKeys).toTypedArray()
                    }
                }
                readBandSessionsRaw(helper, where, args)
            }
            ActivityEditApplication.applyToBands(context, raw)
                .filter { it.startMs >= rangeStart && it.startMs < rangeEnd }
        } else {
            val raw = ActivityDatabase(context).use { helper -> readBandSessionsRaw(helper, "", null) }
            ActivityEditApplication.applyToBands(context, raw)
        }
    } catch (_: Exception) { null }

    private fun readBandSessionsRaw(helper: ActivityDatabase, where: String, args: Array<String>?): List<BandSession> =
        helper.readableDatabase.rawQuery("""SELECT activity_key,legacy_key,start_ms,duration_s,end_ms,avg_hr,max_hr,calories,sport,distance_m,
            timer_s,avg_speed_mps,training_effect,moving_s,extras_json,source_device,source_record,source_sha256
            FROM ${ActivityDatabase.BAND} $where ORDER BY start_ms DESC, activity_key""", args).use { c ->
            buildList { while (c.moveToNext()) {
                val extras = HashMap<String, Double>()
                runCatching { JSONObject(c.getString(14)) }.getOrNull()?.let { o ->
                    for (k in o.keys()) o.optDouble(k, Double.NaN).takeIf { it.isFinite() }?.let { extras[k] = it }
                }
                add(BandSession(
                    startMs = c.getLong(2), durationSeconds = c.getDouble(3),
                    avgHeartRate = c.nullableDouble(5), maxHeartRate = c.nullableDouble(6),
                    calories = c.nullableDouble(7), sport = if (c.isNull(8)) null else c.getInt(8),
                    distanceMeters = c.nullableDouble(9), timerSeconds = c.nullableDouble(10),
                    avgSpeedMps = c.nullableDouble(11), trainingEffect = c.nullableDouble(12),
                    movingSeconds = c.nullableDouble(13), extras = extras,
                    sourceDeviceId = c.getString(15), sourceRecordId = c.getString(16),
                ))
            } }
        }

    /** ActivitiesReadPort backed by the activity database after a complete migration, else the legacy reader. */
    internal class SessionReadPort(private val context: Context) : ActivitiesReadPort {
        private val legacy = DatabaseActivitiesReadPort(context, refreshProjection = {})
        override fun read(excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot = readInternal(null, null, excluded)
        override fun readRange(startMs: Long, endMs: Long, excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot =
            readInternal(startMs, endMs, excluded)
        private fun readInternal(startMs: Long?, endMs: Long?, excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot {
            val sessions = bandSessions(context, startMs, endMs)
            if (sessions != null) return ActivitiesReadSnapshot(sessions = sessions)
            // The legacy reader filters SQL by raw session start. Apply corrections first and filter on the effective
            // start, otherwise a corrected activity crossing a day/range boundary vanishes from both ranges.
            val snapshot = legacy.read(excluded)
            val corrected = ActivityEditApplication.applyToBands(context, snapshot.sessions)
            val filtered = if (startMs != null && endMs != null) {
                corrected.filter { it.startMs >= startMs && it.startMs < endMs }
            } else corrected
            return snapshot.copy(sessions = filtered)
        }
    }
}

/** Resumable, idempotent migration from legacy stores into [ActivityDatabase]. */
private val READ_ONLY_NO_DELETE_HANDLER =
    android.database.DatabaseErrorHandler { /* never delete a corrupt user database during a read-only check */ }

internal object ActivityMigration {
    private const val STATUS_PENDING = "PENDING"
    private const val STATUS_RUNNING = "RUNNING"
    private const val STATUS_COMPLETE = "COMPLETE"
    private const val STATUS_FAILED = "FAILED"
    private const val PHASE_TRACKS = "TRACKS"
    private const val PHASE_BANDS = "BANDS"
    private const val PHASE_PREFS = "PREFS"
    private const val PHASE_DONE = "DONE"
    private const val SIGNATURE_VERSION = "v4"
    private const val LEGACY_REASON = "legacy_without_fit_provenance"
    private const val AMBIGUOUS_SUFFIX = "+ambiguous_series"
    private val ATTRIBUTABLE_SERIES_METRICS = listOf(
        "bpm", "heart_rate", "spo2", "spo2_percent", "steps", "active_calories", "calories",
        "total_calories", "speed", "distance", "active_time", "cadence", "power", "altitude",
        "stress", "respiration", "hrv", "rr_ms"
    )
    private val ATTRIBUTABLE_SERIES_SQL = ATTRIBUTABLE_SERIES_METRICS.joinToString(",") { "'$it'" }
    private fun attributablePredicate(alias: String = ""): String {
        val p = if (alias.isBlank()) "" else "$alias."
        return "(${p}metric LIKE 'activity\\_%' ESCAPE '\\' OR ${p}metric LIKE 'lap\\_%' ESCAPE '\\' OR ${p}metric IN ($ATTRIBUTABLE_SERIES_SQL))"
    }

    fun state(db: SQLiteDatabase): ActivityMigrationInfo {
        val has = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(ActivityDatabase.STATE))
            .use { it.moveToFirst() }
        if (!has) return ActivityMigrationInfo(STATUS_PENDING, PHASE_TRACKS, 0, 0, null)
        return db.rawQuery("SELECT status,phase,migrated_bands,migrated_tracks,last_error FROM ${ActivityDatabase.STATE} WHERE id=1", null)
            .use { c ->
                if (!c.moveToFirst()) ActivityMigrationInfo(STATUS_PENDING, PHASE_TRACKS, 0, 0, null)
                else ActivityMigrationInfo(c.getString(0), c.getString(1), c.getInt(2), c.getInt(3),
                    if (c.isNull(4)) null else c.getString(4))
            }
    }

    fun status(context: Context): ActivityMigrationInfo {
        if (!context.getDatabasePath(ActivityDatabase.NAME).isFile) {
            return ActivityMigrationInfo(STATUS_PENDING, PHASE_TRACKS, 0, 0, null)
        }
        return try {
            ActivityDatabase(context).use { helper -> state(helper.readableDatabase) }
        } catch (e: Exception) {
            // A damaged archive must never block the legacy read path.
            ActivityMigrationInfo(STATUS_FAILED, PHASE_TRACKS, 0, 0, e.javaClass.simpleName)
        }
    }

    fun isStale(context: Context): Boolean {
        if (!context.getDatabasePath(ActivityDatabase.NAME).isFile) return true
        val stored = try {
            ActivityDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery("SELECT legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1", null).use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
                }
            }
        } catch (_: Exception) { null } ?: return true
        return stored != legacySignature(context)
    }

    fun markStale(context: Context) {
        activityStaleWrite(context, legacySignature(context))
    }

    private fun activityStaleWrite(context: Context, signature: String) {
        ActivityDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                markStaleWithSignature(db, signature)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    private fun markStaleWithSignature(db: SQLiteDatabase, signature: String) {
        db.execSQL("INSERT OR REPLACE INTO ${ActivityDatabase.STATE}(id,status,phase,track_cursor_start_ms,track_cursor_id,band_cursor_start_ms,band_cursor_key,migrated_bands,migrated_tracks,last_error,legacy_signature,updated_at_ms) VALUES(1,'PENDING','TRACKS',-1,-1,-1,'',0,0,NULL,?,?)",
            arrayOf<Any>(signature, System.currentTimeMillis()))
    }

    internal enum class SourceFreshness { FRESH, PENDING, STALE, FAILED }

    internal data class SourceCheckResult(
        val state: SourceFreshness,
        val signature: String? = null,
        val error: String? = null,
    )

    internal const val BACKUP_SOURCE_CHECK_PENDING = "source_check_pending"
    internal const val BACKUP_SOURCE_CHECK_FAILED = "source_check_failed"

    internal data class VerificationEvent(
        val trigger: String,
        val mainHashed: Boolean,
        val trackHashed: Boolean,
        val mainHashMs: Long,
        val trackHashMs: Long,
        val eventsMaxId: Long,
        val obsMaxRowId: Long,
        val provMaxRowId: Long,
        val schemaVersion: Long,
        val pending: Boolean,
        val timestampMs: Long = System.currentTimeMillis(),
    )

    /** Test/diagnostic observation only; production leaves the listener null. */
    internal object VerificationProbe {
        @Volatile internal var listener: ((VerificationEvent) -> Unit)? = null
        internal fun emit(event: VerificationEvent) {
            try { listener?.invoke(event) } catch (_: Exception) { }
        }
    }

    private data class CachedSignature(
        val trackToken: String,
        val trackHash: String,
        val mainToken: String,
        val mainHash: String,
        val mainEventsMaxId: Long = -1,
        val mainObsMaxRowId: Long = -1,
        val mainProvMaxRowId: Long = -1,
        val mainSchemaVersion: Long = -1,
        val mainHashDurationMs: Long = 0,
        val verifiedAtMs: Long = 0,
    )

    private data class MainProbe(
        val token: String,
        val eventsMaxId: Long,
        val obsMaxRowId: Long,
        val provMaxRowId: Long,
        val schemaVersion: Long,
    )

    private data class PendingVerification(
        var dueAtMs: Long,
        var scheduled: Boolean = false,
        var inProgress: Boolean = false,
        var failed: Boolean = false,
        var attempts: Int = 0,
        var future: java.util.concurrent.ScheduledFuture<*>? = null,
    )

    private data class MainHashResult(
        val hash: String,
        val token: String,
        val probe: MainProbe?,
        val durationMs: Long,
    )

    private data class PendingCandidate(
        val cached: CachedSignature,
        val probe: MainProbe,
        val cacheKey: String,
    )

    /**
     * Read-only source connections used only to observe SQLite's per-connection data_version. The version changes
     * whenever another connection commits to that database, so repeated Activity list/signature checks become cheap
     * without caching stale values. Bounded LRU entries are closed on eviction; fileKey/generation changes reopen
     * after a file replacement. If a read-only monitor cannot be opened the caller falls back to the old one-shot path.
     */
    private class ReadOnlySourceMonitor(private val maxEntries: Int = 8) {
        private data class Entry(
            val fileKey: Any,
            var fileSize: Long,
            var fileModified: java.nio.file.attribute.FileTime,
            var contentToken: Long,
            val connection: SQLiteDatabase,
            val generation: Long,
            var version: Long,
            /** Distinguishes SQLite checkpoint metadata changes from a normal commit without changing generation. */
            var metadataEpoch: Long = 0L,
        )
        private val entries = LinkedHashMap<String, Entry>(4, 0.75f, true)
        private var nextGeneration = 0L

        data class Snapshot(val usable: Boolean, val connection: SQLiteDatabase?, val token: String)

        private fun readDataVersion(connection: SQLiteDatabase): Long =
            try {
                connection.rawQuery("PRAGMA data_version", null).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else -1L
                }
            } catch (_: Exception) { -1L }

        private fun token(entry: Entry): String =
            if (entry.metadataEpoch == 0L) "${entry.generation}:${entry.version}"
            else "${entry.generation}:${entry.version}:${entry.metadataEpoch}"

        fun snapshot(file: File): Snapshot {
            val path = file.absolutePath
            if (!file.isFile) {
                drop(path)
                return Snapshot(true, null, "absent")
            }
            val attributes = try {
                java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
            } catch (_: Exception) {
                drop(path)
                return Snapshot(false, null, "unreadable")
            }
            val fileKey = attributes.fileKey() ?: run {
                drop(path)
                return Snapshot(false, null, "no-file-key")
            }
            val fileSize = attributes.size()
            val fileModified = attributes.lastModifiedTime()
            var entry = entries[path]
            if (entry != null && entry.fileKey != fileKey) {
                drop(path)
                entry = null
            }
            if (entry != null) {
                val version = readDataVersion(entry.connection)
                if (version < 0L) {
                    drop(path)
                    entry = null
                } else {
                    val contentToken = try {
                        contentToken(path, fileSize)
                    } catch (_: Exception) {
                        drop(path)
                        return Snapshot(false, null, "content-failed")
                    }
                    val metadataChanged = entry.fileSize != fileSize ||
                        entry.fileModified != fileModified ||
                        entry.contentToken != contentToken
                    if (metadataChanged && version == entry.version) {
                        // SQLite checkpoint or same-inode external overwrite: data_version did not change.
                        // Keep the connection/generation, but rotate a metadata epoch so the cached signature can
                        // never be reused as fresh without re-verification. With live history checkFreshness
                        // schedules an immediate background recheck; without live history it still verifies
                        // synchronously (existing overwrite tests remain immediately visible).
                        entry.fileSize = fileSize
                        entry.fileModified = fileModified
                        entry.contentToken = contentToken
                        entry.metadataEpoch++
                        return Snapshot(true, entry.connection, token(entry))
                    } else {
                        // A SQLite commit may change the main file metadata/content while the existing
                        // read-only connection and generation stay valid; keep the generation stable so the cached
                        // source hash is not invalidated just because WAL pages were checkpointed.
                        entry.fileSize = fileSize
                        entry.fileModified = fileModified
                        entry.contentToken = contentToken
                        if (version != entry.version) entry.metadataEpoch = 0L
                        entry.version = version
                        return Snapshot(true, entry.connection, token(entry))
                    }
                }
            }
            val contentToken = try {
                contentToken(path, fileSize)
            } catch (_: Exception) {
                drop(path)
                return Snapshot(false, null, "content-failed")
            }
            val connection = try {
                SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY, READ_ONLY_NO_DELETE_HANDLER)
            } catch (_: Exception) { null }
            if (connection == null) return Snapshot(false, null, "open-failed")
            val version = readDataVersion(connection)
            if (version < 0L) {
                closeQuietly(connection)
                return Snapshot(false, null, "version-failed")
            }
            entry = Entry(fileKey, fileSize, fileModified, contentToken, connection, ++nextGeneration, version)
            entries[path] = entry
            trim()
            return Snapshot(true, entry.connection, token(entry))
        }

        private fun contentToken(path: String, size: Long): Long {
            val fullThreshold = 1_048_576L
            val chunkBytes = 65_536
            fun mix(hash: Long, bytes: ByteArray, length: Int): Long {
                var h = hash
                for (i in 0 until length) {
                    h = (h xor (bytes[i].toLong() and 0xffL)) * -0x100000001b3L
                }
                return h
            }
            java.io.RandomAccessFile(path, "r").use { raf ->
                val seed = -0x340d631b7bdddcdbL xor size
                if (size in 0..fullThreshold) {
                    val bytes = ByteArray(size.toInt())
                    var total = 0
                    while (total < bytes.size) {
                        val n = raf.read(bytes, total, bytes.size - total)
                        if (n <= 0) break
                        total += n
                    }
                    return mix(seed, bytes, total)
                }
                val bytes = ByteArray(chunkBytes)
                var h = seed
                val offsets = longArrayOf(0L, maxOf(0L, (size - chunkBytes) / 2), maxOf(0L, size - chunkBytes))
                for (offset in offsets.distinct()) {
                    raf.seek(offset)
                    val n = raf.read(bytes)
                    if (n > 0) h = mix(h, bytes, n)
                }
                return h
            }
        }

        fun drop(file: File) = drop(file.absolutePath)

        fun clear() {
            entries.values.forEach { closeQuietly(it.connection) }
            entries.clear()
        }

        private fun drop(path: String) {
            entries.remove(path)?.connection?.let(::closeQuietly)
        }

        private fun trim() {
            while (entries.size > maxEntries) {
                val eldest = entries.entries.iterator().next()
                entries.remove(eldest.key)
                closeQuietly(eldest.value.connection)
            }
        }

        private fun closeQuietly(connection: SQLiteDatabase) {
            try { connection.close() } catch (_: Exception) { }
        }
    }

    private val sourceMonitor = ReadOnlySourceMonitor()
    private val stateLock = Any()
    private val hashLock = ReentrantLock()
    private val signatureCache = object : LinkedHashMap<String, CachedSignature>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSignature>?): Boolean =
            size > 8
    }
    private val pendingLock = Any()
    private const val VERIFICATION_DEFER_MS = 2_000L
    private val pendingVerifications = HashMap<String, PendingVerification>()
    private val verificationExecutor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "activity-source-verification").apply { isDaemon = true }
        }
    }

    private class OrderedDigest {
        private val md = java.security.MessageDigest.getInstance("SHA-256")
        private var buffer = ByteArray(65_536)
        private var pos = 0

        private fun flush() {
            if (pos > 0) { md.update(buffer, 0, pos); pos = 0 }
        }

        private fun ensure(extra: Int) {
            if (pos + extra > buffer.size) flush()
            if (extra > buffer.size) buffer = ByteArray(extra)
        }

        fun writeByte(value: Int) {
            ensure(1); buffer[pos++] = (value and 0xff).toByte()
        }

        fun writeInt(value: Int) {
            ensure(4)
            buffer[pos++] = (value ushr 24).toByte(); buffer[pos++] = (value ushr 16).toByte()
            buffer[pos++] = (value ushr 8).toByte(); buffer[pos++] = value.toByte()
        }

        fun writeLong(value: Long) {
            ensure(8)
            for (shift in 56 downTo 0 step 8) buffer[pos++] = (value ushr shift).toByte()
        }

        fun writeDouble(value: Double) = writeLong(java.lang.Double.doubleToRawLongBits(value))

        fun writeString(value: String?) {
            if (value == null) { writeByte(0xff); return }
            writeByte(0x01)
            writeInt(value.length)
            ensure(value.length * 2)
            for (ch in value) {
                val code = ch.code
                buffer[pos++] = (code ushr 8).toByte()
                buffer[pos++] = code.toByte()
            }
        }

        fun writeTag(tag: String) { writeByte(0x7e); writeString(tag) }

        fun writeNullableDouble(c: Cursor, index: Int) {
            if (c.isNull(index)) writeByte(0) else { writeByte(1); writeDouble(c.getDouble(index)) }
        }

        fun writeNullableLong(c: Cursor, index: Int) {
            if (c.isNull(index)) writeByte(0) else { writeByte(1); writeLong(c.getLong(index)) }
        }

        fun finish(): String {
            flush()
            val bytes = md.digest()
            val out = CharArray(bytes.size * 2)
            val digits = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xff
                out[i * 2] = digits[v ushr 4]
                out[i * 2 + 1] = digits[v and 0x0f]
            }
            return String(out)
        }
    }

    /**
     * Ordered content hash of all main-DB source rows that can affect the Activity archive or its visible
     * fields. Every column is hashed with length/fixed-width framing in deterministic primary-key order, so
     * swaps or opposing changes that preserve aggregates still change the hash.
     */
    private fun hashMain(db: SQLiteDatabase?): String {
        val digest = OrderedDigest()
        digest.writeTag("observations")
        if (db != null) {
            db.rawQuery("""SELECT device_id,metric,measured_at_ms,value,unit,sample_id
                FROM observations WHERE ${attributablePredicate()}""", null).use { c ->
                while (c.moveToNext()) {
                    digest.writeString(c.getString(0)); digest.writeString(c.getString(1))
                    digest.writeLong(c.getLong(2)); digest.writeDouble(c.getDouble(3))
                    digest.writeString(c.getString(4)); digest.writeString(c.getString(5))
                }
            }
        }
        digest.writeTag("unified")
        if (db != null) {
            val hasUnified = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='unified_measurements'", null)
                .use { it.moveToFirst() }
            if (hasUnified) {
                db.rawQuery("""SELECT device_id,metric,measured_at_ms,value,unit,sample_id
                    FROM unified_measurements
                    WHERE origin='band' AND display_duplicate=0 AND ${attributablePredicate()}""", null).use { c ->
                    while (c.moveToNext()) {
                        digest.writeString(c.getString(0)); digest.writeString(c.getString(1))
                        digest.writeLong(c.getLong(2)); digest.writeDouble(c.getDouble(3))
                        digest.writeString(c.getString(4)); digest.writeString(c.getString(5))
                    }
                }
            }
        }
        digest.writeTag("provenance")
        if (db != null) {
            db.rawQuery("""SELECT sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,
                    global_message_number,field_number,quality,decoder_version
                FROM fit_observation_provenance""", null).use { c ->
                while (c.moveToNext()) {
                    digest.writeString(c.getString(0)); digest.writeString(c.getString(1))
                    digest.writeString(c.getString(2)); digest.writeLong(c.getLong(3))
                    digest.writeString(c.getString(4)); digest.writeLong(c.getLong(5))
                    digest.writeLong(c.getLong(6)); digest.writeLong(c.getLong(7))
                    digest.writeString(c.getString(8)); digest.writeString(c.getString(9))
                }
            }
        }
        return digest.finish()
    }

    /** Ordered content hash of all track sessions and points, including provider and all optional point fields. */
    private fun hashTrack(db: SQLiteDatabase?): String {
        val digest = OrderedDigest()
        digest.writeTag("sessions")
        if (db != null) {
            db.rawQuery("SELECT id,start_ms,end_ms,label FROM sessions", null).use { c ->
                while (c.moveToNext()) {
                    digest.writeLong(c.getLong(0)); digest.writeLong(c.getLong(1))
                    digest.writeNullableLong(c, 2); digest.writeString(if (c.isNull(3)) null else c.getString(3))
                }
            }
        }
        digest.writeTag("points")
        if (db != null) {
            db.rawQuery("""SELECT session_id,time_ms,provider,lat,lon,accuracy_m,altitude_m,speed_mps,bearing_deg
                FROM points""", null).use { c ->
                while (c.moveToNext()) {
                    digest.writeLong(c.getLong(0)); digest.writeLong(c.getLong(1))
                    digest.writeString(c.getString(2)); digest.writeDouble(c.getDouble(3)); digest.writeDouble(c.getDouble(4))
                    digest.writeNullableDouble(c, 5); digest.writeNullableDouble(c, 6)
                    digest.writeNullableDouble(c, 7); digest.writeNullableDouble(c, 8)
                }
            }
        }
        return digest.finish()
    }

    @android.annotation.TargetApi(35)
    private fun <T> withReadSnapshotApi35(connection: SQLiteDatabase, block: () -> T): T {
        connection.beginTransactionReadOnly()
        return try { block() } finally { connection.endTransaction() }
    }

    private fun <T> withReadSnapshot(connection: SQLiteDatabase, block: () -> T): T =
        if (android.os.Build.VERSION.SDK_INT >= 35) withReadSnapshotApi35(connection, block) else block()

    private fun pragmaLong(db: SQLiteDatabase, pragma: String): Long =
        db.rawQuery("PRAGMA $pragma", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else -1L
        }

    private fun queryLongOrThrow(db: SQLiteDatabase, sql: String): Long =
        db.rawQuery(sql, null).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        }

    private fun readMainProbe(db: SQLiteDatabase, generation: Long, knownVersion: Long? = null): MainProbe? = try {
        val version = knownVersion ?: pragmaLong(db, "data_version")
        if (version < 0L) return null
        val events = queryLongOrThrow(db, "SELECT COALESCE(MAX(id),0) FROM events")
        val obs = queryLongOrThrow(db, "SELECT COALESCE(MAX(rowid),0) FROM observations")
        val prov = queryLongOrThrow(db, "SELECT COALESCE(MAX(rowid),0) FROM fit_observation_provenance")
        val schema = pragmaLong(db, "schema_version")
        if (schema < 0L) null else MainProbe("$generation:$version", events, obs, prov, schema)
    } catch (_: Exception) { null }

    private fun tokenGeneration(token: String): Long? = token.substringBefore(':').toLongOrNull()
    private fun tokenVersion(token: String): Long? =
        token.substringAfter(':').substringBefore(':').toLongOrNull()

    private fun hashMainFresh(main: File, trigger: String): MainHashResult {
        if (!main.isFile) {
            val hash = hashMain(null)
            VerificationProbe.emit(VerificationEvent(
                trigger = trigger, mainHashed = true, trackHashed = false, mainHashMs = 0L, trackHashMs = 0L,
                eventsMaxId = -1L, obsMaxRowId = -1L, provMaxRowId = -1L, schemaVersion = -1L, pending = false,
            ))
            return MainHashResult(hash, "", null, 0L)
        }
        val start = System.nanoTime()
        val connection = SQLiteDatabase.openDatabase(main.path, null, SQLiteDatabase.OPEN_READONLY, READ_ONLY_NO_DELETE_HANDLER)
        try {
            var probe: MainProbe? = null
            val hash = withReadSnapshot(connection) {
                probe = readMainProbe(connection, 0L, null)
                hashMain(connection)
            }
            val durationMs = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
            VerificationProbe.emit(VerificationEvent(
                trigger = trigger, mainHashed = true, trackHashed = false, mainHashMs = durationMs, trackHashMs = 0L,
                eventsMaxId = probe?.eventsMaxId ?: -1L, obsMaxRowId = probe?.obsMaxRowId ?: -1L,
                provMaxRowId = probe?.provMaxRowId ?: -1L, schemaVersion = probe?.schemaVersion ?: -1L,
                pending = false,
            ))
            return MainHashResult(hash, "", probe, durationMs)
        } finally {
            try { connection.close() } catch (_: Exception) { }
        }
    }

    private fun hashTrackFresh(track: File, trigger: String): Pair<String, Long> {
        if (!track.isFile) {
            val hash = hashTrack(null)
            VerificationProbe.emit(VerificationEvent(
                trigger = trigger, mainHashed = false, trackHashed = true, mainHashMs = 0L, trackHashMs = 0L,
                eventsMaxId = -1L, obsMaxRowId = -1L, provMaxRowId = -1L, schemaVersion = -1L, pending = false,
            ))
            return hash to 0L
        }
        val start = System.nanoTime()
        val connection = SQLiteDatabase.openDatabase(track.path, null, SQLiteDatabase.OPEN_READONLY, READ_ONLY_NO_DELETE_HANDLER)
        try {
            val hash = withReadSnapshot(connection) { hashTrack(connection) }
            val durationMs = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(0L)
            VerificationProbe.emit(VerificationEvent(
                trigger = trigger, mainHashed = false, trackHashed = true, mainHashMs = 0L, trackHashMs = durationMs,
                eventsMaxId = -1L, obsMaxRowId = -1L, provMaxRowId = -1L, schemaVersion = -1L, pending = false,
            ))
            return hash to durationMs
        } finally {
            try { connection.close() } catch (_: Exception) { }
        }
    }

    private fun isErrorSignature(signature: String?): Boolean =
        signature == null || !signature.startsWith("$SIGNATURE_VERSION:") || signature.contains(":error")


    /** True while the last in-process background source check failed and has not yet been superseded. */
    internal fun hasFailedBackgroundVerification(context: Context): Boolean {
        val main = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        val track = context.getDatabasePath(PositionTrackStore.NAME)
        val cacheKey = main.absolutePath + "\u0000" + track.absolutePath
        return synchronized(pendingLock) { pendingVerifications[cacheKey]?.failed == true }
    }
    internal fun isUsableSourceSignature(signature: String?): Boolean = !isErrorSignature(signature)

    /** Pure signature of the exact main/track snapshots that a database backup is about to write. */
    internal fun sourceSignatureForBackup(mainDb: SQLiteDatabase, trackDb: SQLiteDatabase?): String {
        val mainStart = System.nanoTime()
        val probe = try { readMainProbe(mainDb, 0L, null) } catch (_: Exception) { null }
        val mainHash = hashMain(mainDb)
        val mainMs = ((System.nanoTime() - mainStart) / 1_000_000L).coerceAtLeast(1L)
        val trackStart = System.nanoTime()
        val trackHash = hashTrack(trackDb)
        val trackMs = ((System.nanoTime() - trackStart) / 1_000_000L).coerceAtLeast(0L)
        VerificationProbe.emit(VerificationEvent(
            trigger = "backup_snapshot_verify", mainHashed = true, trackHashed = true,
            mainHashMs = mainMs, trackHashMs = trackMs,
            eventsMaxId = probe?.eventsMaxId ?: -1L, obsMaxRowId = probe?.obsMaxRowId ?: -1L,
            provMaxRowId = probe?.provMaxRowId ?: -1L, schemaVersion = probe?.schemaVersion ?: -1L,
            pending = false,
        ))
        return "$SIGNATURE_VERSION:$mainHash|$trackHash"
    }

    fun legacySignature(context: Context): String = exactSignature(context, "explicit")

    private fun exactSignature(context: Context, trigger: String): String {
        val main = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        val track = context.getDatabasePath(PositionTrackStore.NAME)
        val cacheKey = main.absolutePath + "\u0000" + track.absolutePath
        synchronized(stateLock) {
            val mainSnapshot = sourceMonitor.snapshot(main)
            val trackSnapshot = sourceMonitor.snapshot(track)
            if (!mainSnapshot.usable || !trackSnapshot.usable) return legacySignatureDirect(context, trigger)
            val cached = signatureCache[cacheKey]
            if (cached != null && cached.mainToken == mainSnapshot.token && cached.trackToken == trackSnapshot.token) {
                return "$SIGNATURE_VERSION:${cached.mainHash}|${cached.trackHash}"
            }
        }
        hashLock.lock()
        try {
            var mainToken = ""
            var trackToken = ""
            var prior: CachedSignature? = null
            synchronized(stateLock) {
                val mainSnapshot = sourceMonitor.snapshot(main)
                val trackSnapshot = sourceMonitor.snapshot(track)
                if (!mainSnapshot.usable || !trackSnapshot.usable) return legacySignatureDirect(context, trigger)
                prior = signatureCache[cacheKey]
                if (prior != null && prior.mainToken == mainSnapshot.token && prior.trackToken == trackSnapshot.token) {
                    return "$SIGNATURE_VERSION:${prior.mainHash}|${prior.trackHash}"
                }
                mainToken = mainSnapshot.token
                trackToken = trackSnapshot.token
            }
            val priorCache = prior
            val mainHash: String
            val mainProbe: MainProbe?
            val mainDuration: Long
            if (priorCache != null && priorCache.mainToken == mainToken) {
                mainHash = priorCache.mainHash
                mainProbe = MainProbe(priorCache.mainToken, priorCache.mainEventsMaxId, priorCache.mainObsMaxRowId,
                    priorCache.mainProvMaxRowId, priorCache.mainSchemaVersion)
                mainDuration = priorCache.mainHashDurationMs
            } else if (mainToken == "absent") {
                mainHash = hashMain(null)
                mainProbe = null
                mainDuration = 0L
                VerificationProbe.emit(VerificationEvent(
                    trigger = trigger, mainHashed = true, trackHashed = false, mainHashMs = 0L, trackHashMs = 0L,
                    eventsMaxId = -1L, obsMaxRowId = -1L, provMaxRowId = -1L, schemaVersion = -1L, pending = false,
                ))
            } else try {
                val result = hashMainFresh(main, trigger)
                mainHash = result.hash
                mainProbe = result.probe
                mainDuration = result.durationMs
            } catch (_: Exception) {
                return legacySignatureDirect(context, trigger)
            }

            val trackHash: String
            if (priorCache != null && priorCache.trackToken == trackToken) {
                trackHash = priorCache.trackHash
            } else if (trackToken == "absent") {
                trackHash = hashTrack(null)
                VerificationProbe.emit(VerificationEvent(
                    trigger = trigger, mainHashed = false, trackHashed = true, mainHashMs = 0L, trackHashMs = 0L,
                    eventsMaxId = -1L, obsMaxRowId = -1L, provMaxRowId = -1L, schemaVersion = -1L, pending = false,
                ))
            } else try {
                val result = hashTrackFresh(track, trigger)
                trackHash = result.first
            } catch (_: Exception) {
                return legacySignatureDirect(context, trigger)
            }

            synchronized(stateLock) {
                signatureCache[cacheKey] = CachedSignature(
                    trackToken = trackToken,
                    trackHash = trackHash,
                    mainToken = mainToken,
                    mainHash = mainHash,
                    mainEventsMaxId = mainProbe?.eventsMaxId ?: -1L,
                    mainObsMaxRowId = mainProbe?.obsMaxRowId ?: -1L,
                    mainProvMaxRowId = mainProbe?.provMaxRowId ?: -1L,
                    mainSchemaVersion = mainProbe?.schemaVersion ?: -1L,
                    mainHashDurationMs = mainDuration,
                    verifiedAtMs = System.currentTimeMillis(),
                )
            }
            return "$SIGNATURE_VERSION:$mainHash|$trackHash"
        } finally {
            hashLock.unlock()
        }
    }

    internal fun checkFreshness(context: Context, storedSignature: String): SourceCheckResult {
        val main = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        val track = context.getDatabasePath(PositionTrackStore.NAME)
        val cacheKey = main.absolutePath + "\u0000" + track.absolutePath
        var directResult: SourceCheckResult? = null
        var fallbackDirect = false
        var exactTrigger: String? = null
        var migratingCheck = false
        var migratingSignature: String? = null
        var candidate: PendingCandidate? = null
        var metadataOnlyRecheck = false
        synchronized(stateLock) {
            val mainSnapshot = sourceMonitor.snapshot(main)
            val trackSnapshot = sourceMonitor.snapshot(track)
            if (!mainSnapshot.usable || !trackSnapshot.usable) {
                fallbackDirect = true
            } else {
                val cached = signatureCache[cacheKey]
                if (cached == null) {
                    exactTrigger = "sync_cold"
                } else if (trackSnapshot.token != cached.trackToken) {
                    exactTrigger = "sync_track_or_source"
                } else if (mainSnapshot.token == cached.mainToken) {
                    val signature = "$SIGNATURE_VERSION:${cached.mainHash}|${cached.trackHash}"
                    if (signature == storedSignature) directResult = SourceCheckResult(SourceFreshness.FRESH)
                    else {
                        migratingCheck = true
                        migratingSignature = signature
                    }
                } else {
                    val sameGeneration = tokenGeneration(mainSnapshot.token) != null &&
                        tokenGeneration(mainSnapshot.token) == tokenGeneration(cached.mainToken)
                    val metadataOnly = sameGeneration &&
                        tokenVersion(mainSnapshot.token) != null &&
                        tokenVersion(mainSnapshot.token) == tokenVersion(cached.mainToken) &&
                        mainSnapshot.token != cached.mainToken
                    if (sameGeneration && mainSnapshot.connection != null) {
                        val generation = tokenGeneration(mainSnapshot.token)!!
                        val probe = try {
                            withReadSnapshot(mainSnapshot.connection) {
                                val version = pragmaLong(mainSnapshot.connection, "data_version")
                                readMainProbe(mainSnapshot.connection, generation, version)
                            }
                        } catch (_: Exception) { null }
                        val liveHistory = cached.mainEventsMaxId > 0L
                        val liveAdvanced = probe != null && probe.eventsMaxId > cached.mainEventsMaxId
                        if (probe != null && mainSnapshot.token != cached.mainToken &&
                            cached.mainEventsMaxId >= 0L &&
                            (liveHistory || liveAdvanced)) {
                            metadataOnlyRecheck = metadataOnly
                            candidate = PendingCandidate(cached, probe, cacheKey)
                        } else {
                            exactTrigger = "sync_source_changed"
                        }
                    } else {
                        exactTrigger = "sync_source_changed"
                    }
                }
            }
        }
        if (fallbackDirect) {
            val signature = try { legacySignatureDirect(context, "direct_fallback") } catch (t: Throwable) {
                return SourceCheckResult(SourceFreshness.FAILED, error = t.javaClass.simpleName)
            }
            if (isErrorSignature(signature)) return SourceCheckResult(SourceFreshness.FAILED, error = signature)
            return if (signature == storedSignature) SourceCheckResult(SourceFreshness.FRESH)
            else SourceCheckResult(SourceFreshness.STALE, signature)
        }
        directResult?.let { return it }
        if (migratingCheck) {
            val migrating = synchronized(pendingLock) {
                pendingVerifications[cacheKey]?.let { it.inProgress && !it.failed } == true
            }
            return if (migrating) SourceCheckResult(SourceFreshness.PENDING)
            else SourceCheckResult(SourceFreshness.STALE, migratingSignature)
        }
        val pendingCandidate = candidate
        if (pendingCandidate != null) {
            val markerChanged = pendingCandidate.probe.obsMaxRowId != pendingCandidate.cached.mainObsMaxRowId ||
                pendingCandidate.probe.provMaxRowId != pendingCandidate.cached.mainProvMaxRowId
            val liveAdvanced = pendingCandidate.probe.eventsMaxId > pendingCandidate.cached.mainEventsMaxId
            val immediate = markerChanged || !liveAdvanced || metadataOnlyRecheck
            val pendingState = synchronized(pendingLock) {
                val existing = pendingVerifications[pendingCandidate.cacheKey]
                if (existing?.failed == true) {
                    pendingVerifications.remove(pendingCandidate.cacheKey)
                    "failed"
                } else {
                    registerPendingLocked(context, pendingCandidate.cacheKey, pendingCandidate.cached, immediate = immediate)
                    "pending"
                }
            }
            if (pendingState == "pending") {
                val cachedSignature = "$SIGNATURE_VERSION:${pendingCandidate.cached.mainHash}|${pendingCandidate.cached.trackHash}"
                if (storedSignature == cachedSignature) return SourceCheckResult(SourceFreshness.PENDING)
                val active = synchronized(pendingLock) {
                    pendingVerifications[pendingCandidate.cacheKey]?.let { (it.inProgress || it.scheduled) && !it.failed } == true
                }
                if (active) return SourceCheckResult(SourceFreshness.PENDING)
                return SourceCheckResult(SourceFreshness.STALE, cachedSignature)
            }
            exactTrigger = "sync_source_changed"
        }
        val signature = try { exactSignature(context, exactTrigger ?: "sync_source_changed") } catch (t: Throwable) {
            return SourceCheckResult(SourceFreshness.FAILED, error = t.javaClass.simpleName)
        }
        if (isErrorSignature(signature)) return SourceCheckResult(SourceFreshness.FAILED, error = signature)
        return if (signature == storedSignature) SourceCheckResult(SourceFreshness.FRESH)
        else SourceCheckResult(SourceFreshness.STALE, signature)
    }

    private fun registerPendingLocked(context: Context, cacheKey: String, cached: CachedSignature, immediate: Boolean) {
        val now = System.currentTimeMillis()
        var existing = pendingVerifications[cacheKey]
        if (existing == null) {
            val intervalMs = (cached.mainHashDurationMs.coerceAtLeast(1L) * 8L).coerceIn(2_000L, 30_000L)
            val dueAt = if (immediate) now else now + intervalMs
            existing = PendingVerification(dueAtMs = dueAt).also { pendingVerifications[cacheKey] = it }
            VerificationProbe.emit(VerificationEvent(
                trigger = if (immediate) "deferred_live_relevant_insert" else "deferred_live_only",
                mainHashed = false, trackHashed = false, mainHashMs = 0L, trackHashMs = 0L,
                eventsMaxId = -1L, obsMaxRowId = -1L, provMaxRowId = -1L, schemaVersion = -1L, pending = true,
            ))
        } else if (immediate && !existing.inProgress && existing.dueAtMs > now) {
            existing.future?.cancel(false)
            existing.future = null
            existing.scheduled = false
            existing.dueAtMs = now
            VerificationProbe.emit(VerificationEvent(
                trigger = "deferred_relevant_escalated", mainHashed = false, trackHashed = false,
                mainHashMs = 0L, trackHashMs = 0L, eventsMaxId = -1L, obsMaxRowId = -1L,
                provMaxRowId = -1L, schemaVersion = -1L, pending = true,
            ))
        }
        val entry = existing
        if (entry.scheduled || entry.inProgress) return
        val delay = (entry.dueAtMs - now).coerceAtLeast(0L)
        entry.scheduled = true
        try {
            entry.future = verificationExecutor.schedule(
                { runPendingVerification(context, cacheKey) }, delay, TimeUnit.MILLISECONDS
            )
        } catch (_: Exception) {
            entry.scheduled = false
            entry.failed = true
            entry.future = null
        }
    }

    private fun restoreInProgress(): Boolean =
        de.pulselibre.PendingRestoreRecovery.isRunning || de.pulselibre.RestoreQuiescenceGate.isExclusive()

    /** Keep a pending check alive while restore/reset owns the exclusive quiescence gate. */
    private fun deferPendingVerification(context: Context, cacheKey: String, entry: PendingVerification) {
        val delayMs = VERIFICATION_DEFER_MS
        synchronized(pendingLock) {
            if (pendingVerifications[cacheKey] !== entry) return
            entry.inProgress = false
            entry.scheduled = false
            entry.future = null
            entry.dueAtMs = System.currentTimeMillis() + delayMs
            entry.scheduled = true
            try {
                entry.future = verificationExecutor.schedule(
                    { runPendingVerification(context, cacheKey) }, delayMs, TimeUnit.MILLISECONDS
                )
            } catch (_: Exception) {
                entry.scheduled = false
                entry.failed = true
                entry.future = null
            }
        }
    }

    private fun runPendingVerification(context: Context, cacheKey: String) {
        val entry = synchronized(pendingLock) {
            val current = pendingVerifications[cacheKey] ?: return
            if (current.inProgress) return
            current
        }
        // Background verification can write the Activity database. Hold the same writer lease as
        // ActivityMigrationWorker and never write while restore/reset owns the exclusive gate or a
        // pending-restore recovery is still running. If unavailable, retry later without consuming data.
        if (restoreInProgress()) {
            deferPendingVerification(context, cacheKey, entry)
            return
        }
        val lease = try {
            de.pulselibre.RestoreQuiescenceGate.beginWriter()
        } catch (_: Throwable) { null }
        if (lease == null) {
            deferPendingVerification(context, cacheKey, entry)
            return
        }
        synchronized(pendingLock) {
            if (pendingVerifications[cacheKey] !== entry) {
                lease.release()
                return
            }
            entry.scheduled = false
            entry.future = null
            entry.inProgress = true
            entry.attempts++
        }
        var succeeded = false
        var deferred = false
        try {
            val signature = exactSignature(context, "background_recheck")
            if (isErrorSignature(signature)) throw IllegalStateException("background source verification failed")
            if (restoreInProgress()) {
                // A restore/reset may have acquired the exclusive gate while the hash was running.
                // Do not even read/modify archive state; release the writer lease and retry later.
                deferred = true
            } else {
                val stored = readStoredSignature(context)
                if (stored != null && stored != signature) {
                    VerificationProbe.emit(VerificationEvent(
                        trigger = "background_mismatch_migration", mainHashed = false, trackHashed = false,
                        mainHashMs = 0L, trackHashMs = 0L, eventsMaxId = -1L, obsMaxRowId = -1L,
                        provMaxRowId = -1L, schemaVersion = -1L, pending = false,
                    ))
                    // The exclusive gate may have been acquired while the probe/test ran.
                    if (restoreInProgress()) {
                        deferred = true
                    } else {
                        migrateAllWithSignature(context, signature)
                    }
                }
            }
            if (!deferred) succeeded = true
        } catch (_: Throwable) {
            if (!deferred) {
                synchronized(pendingLock) {
                    entry.inProgress = false
                    entry.failed = true
                }
            }
        } finally {
            lease.release()
            if (deferred) {
                deferPendingVerification(context, cacheKey, entry)
            } else if (succeeded) {
                synchronized(pendingLock) {
                    entry.inProgress = false
                    if (pendingVerifications[cacheKey] === entry) pendingVerifications.remove(cacheKey)
                }
            } else {
                synchronized(pendingLock) { entry.inProgress = false }
            }
        }
    }

    /** Test-only simulation of a fresh process: drops monitor connections, hashes and scheduled pending checks. */
    internal fun resetCachesForTest() {
        synchronized(stateLock) {
            sourceMonitor.clear()
            signatureCache.clear()
        }
        synchronized(pendingLock) {
            pendingVerifications.values.forEach { it.future?.cancel(false) }
            pendingVerifications.clear()
        }
    }

    private fun readStoredSignature(context: Context): String? = try {
        ActivityDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery("SELECT legacy_signature FROM ${ActivityDatabase.STATE} WHERE id=1", null)
                .use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
        }
    } catch (_: Exception) { null }

    private fun legacySignatureDirect(context: Context, trigger: String): String {
        val main = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        val track = context.getDatabasePath(PositionTrackStore.NAME)
        val start = System.nanoTime()
        val mainHash = if (!main.isFile) hashMain(null) else {
            val raw = try { SQLiteDatabase.openDatabase(main.path, null, SQLiteDatabase.OPEN_READONLY, READ_ONLY_NO_DELETE_HANDLER) } catch (_: Exception) { null }
            if (raw != null) {
                try { raw.use { hashMain(it) } } catch (_: Exception) { "main:error" }
            } else "main:error"
        }
        val mainMs = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(0L)
        val trackStart = System.nanoTime()
        val trackHash = if (!track.isFile) hashTrack(null) else {
            val raw = try { SQLiteDatabase.openDatabase(track.path, null, SQLiteDatabase.OPEN_READONLY, READ_ONLY_NO_DELETE_HANDLER) } catch (_: Exception) { null }
            if (raw != null) {
                try { raw.use { hashTrack(it) } } catch (_: Exception) { "track:error" }
            } else "track:error"
        }
        val trackMs = ((System.nanoTime() - trackStart) / 1_000_000L).coerceAtLeast(0L)
        VerificationProbe.emit(VerificationEvent(
            trigger = trigger, mainHashed = true, trackHashed = true, mainHashMs = mainMs, trackHashMs = trackMs,
            eventsMaxId = -1L, obsMaxRowId = -1L, provMaxRowId = -1L, schemaVersion = -1L, pending = false,
        ))
        return "$SIGNATURE_VERSION:$mainHash|$trackHash"
    }

    fun migrateAll(context: Context, maxBatches: Int = 10000): ActivityMigrationInfo {
        var info = status(context)
        if (info.complete && isStale(context)) markStale(context)
        var n = 0
        while (n < maxBatches) {
            info = migrateBatch(context, 64)
            if (info.complete || info.failed) return info
            n++
        }
        return info
    }

    fun migrateBatch(context: Context, maxItems: Int = 64): ActivityMigrationInfo =
        synchronized(MIGRATION_LOCK) { migrateBatchLocked(context, maxItems) }

    internal fun migrateBatchTrusted(context: Context, maxItems: Int, signature: String): ActivityMigrationInfo =
        synchronized(MIGRATION_LOCK) { migrateBatchLocked(context, maxItems, signature) }

    private fun migrateBatchWithSignature(context: Context, maxItems: Int, signature: String?): ActivityMigrationInfo =
        synchronized(MIGRATION_LOCK) { migrateBatchLocked(context, maxItems, signature) }

    private fun migrateAllWithSignature(context: Context, signature: String): ActivityMigrationInfo {
        var info = status(context)
        var n = 0
        while (n < 10000) {
            info = migrateBatchWithSignature(context, 64, if (n == 0) signature else null)
            if (info.complete || info.failed) return info
            n++
        }
        return info
    }

    private fun migrateBatchLocked(context: Context, maxItems: Int, trustedSignature: String? = null): ActivityMigrationInfo {
        require(maxItems > 0)
        val helper = ActivityDatabase(context)
        val db = helper.writableDatabase
        try {
            var state = readState(db)
            if (state.status == STATUS_COMPLETE) {
                if (trustedSignature == null) {
                    if (!isStale(context)) return status(context)
                    markStale(context)
                } else {
                    markStaleWithSignature(db, trustedSignature)
                }
                state = readState(db)
            }
            var signature = trustedSignature
                ?: state.signature?.takeIf { it.startsWith("$SIGNATURE_VERSION:") }
                ?: legacySignature(context)
            var phase = if (state.phase == PHASE_DONE) PHASE_TRACKS else state.phase
            var trackStart = state.trackStart
            var trackId = state.trackId
            var bandStart = state.bandStart
            var bandKey = state.bandKey
            var bandsMigrated = state.bands
            var tracksMigrated = state.tracks
            var budget = maxItems
            updateState(db, STATUS_RUNNING, phase, trackStart, trackId, bandStart, bandKey, bandsMigrated, tracksMigrated, null, signature)

            while (budget > 0 && phase != PHASE_DONE) {
                when (phase) {
                    PHASE_TRACKS -> {
                        // Do not create an empty position store merely because it did not exist before migration.
                        if (!context.getDatabasePath(PositionTrackStore.NAME).isFile) {
                            phase = PHASE_BANDS
                            updateState(db, STATUS_RUNNING, phase, trackStart, trackId, bandStart, bandKey, bandsMigrated, tracksMigrated, null, signature)
                        } else {
                            val (tracks, more) = PositionTrackStore(context).use { store ->
                                val remaining = store.sessions()
                                    .sortedWith(compareBy<PositionSession> { it.startMs }.thenBy { it.id })
                                    .filter { it.startMs > trackStart || (it.startMs == trackStart && it.id > trackId) }
                                val selected = remaining.take(budget)
                                selected.map { it to store.points(it.id) } to (remaining.size > selected.size)
                            }
                            val mainPath = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
                            val mainHelper = if (mainPath.isFile) CirqaDatabase(context) else null
                            try {
                                val mainDb = mainHelper?.writableDatabase
                                db.beginTransaction()
                                try {
                                    for ((session, points) in tracks) {
                                        db.putOrThrow(ActivityDatabase.TRACKS) {
                                            put("track_id", session.id); put("track_key", ActivityKeys.trackKey(session.startMs))
                                            put("start_ms", session.startMs); put("end_ms", session.endMs); put("label", session.label)
                                            put("updated_at_ms", System.currentTimeMillis())
                                        }
                                        // Replace points whose timestamp is still present in the source (e.g. a
                                        // corrected provider/coordinate). Points at timestamps absent from the source
                                        // remain as secured archive rows.
                                        for (timeMs in points.map { it.timeMs }.distinct()) {
                                            db.delete(ActivityDatabase.POINTS, "track_id=? AND time_ms=?",
                                                arrayOf(session.id.toString(), timeMs.toString()))
                                        }
                                        for (p in points) {
                                            db.putOrThrow(ActivityDatabase.POINTS) {
                                                put("track_id", session.id); put("time_ms", p.timeMs); put("provider", p.provider ?: "")
                                                put("lat", p.latitude); put("lon", p.longitude)
                                                put("accuracy_m", p.accuracyMeters?.toDouble()); put("altitude_m", p.altitudeMeters)
                                                put("speed_mps", p.speedMps?.toDouble()); put("bearing_deg", p.bearingDeg?.toDouble())
                                            }
                                        }
                                        if (mainDb != null) migrateTrackHealth(mainDb, db, session, points)
                                        tracksMigrated++
                                    }
                                    if (tracks.isNotEmpty()) {
                                        trackStart = tracks.last().first.startMs; trackId = tracks.last().first.id
                                    }
                                    if (!more) { phase = PHASE_BANDS }
                                    updateState(db, STATUS_RUNNING, phase, trackStart, trackId, bandStart, bandKey, bandsMigrated, tracksMigrated, null, signature)
                                    db.setTransactionSuccessful()
                                } finally { db.endTransaction() }
                            } finally { mainHelper?.close() }
                            budget -= tracks.size
                            if (tracks.isEmpty() && phase == PHASE_TRACKS) { phase = PHASE_BANDS }
                        }
                    }
                    PHASE_BANDS -> {
                        val allBands = legacyBandsIfPresent(context)
                        val remaining = allBands.filter {
                            it.startMs > bandStart || (it.startMs == bandStart && it.sessionKey > bandKey)
                        }
                        val bands = remaining.take(budget)
                        if (bands.isEmpty() && remaining.isEmpty()) {
                            phase = PHASE_PREFS
                            updateState(db, STATUS_RUNNING, phase, trackStart, trackId, bandStart, bandKey, bandsMigrated, tracksMigrated, null, signature)
                        } else {
                            CirqaDatabase(context).use { main ->
                                val mainDb = main.writableDatabase
                                db.beginTransaction()
                                try {
                                    for (session in bands) migrateSession(mainDb, db, session, allBands)
                                    if (bands.isNotEmpty()) {
                                        bandStart = bands.last().startMs; bandKey = bands.last().sessionKey
                                    }
                                    bandsMigrated += bands.size
                                    val more = remaining.size > bands.size
                                    if (!more) { phase = PHASE_PREFS }
                                    updateState(db, STATUS_RUNNING, phase, trackStart, trackId, bandStart, bandKey, bandsMigrated, tracksMigrated, null, signature)
                                    db.setTransactionSuccessful()
                                } finally { db.endTransaction() }
                            }
                            budget -= bands.size
                            if (bands.isEmpty() && phase == PHASE_BANDS) phase = PHASE_PREFS
                        }
                    }
                    PHASE_PREFS -> {
                        db.beginTransaction()
                        try {
                            syncPreferencesInTransaction(context, db)
                            phase = PHASE_DONE
                            updateState(db, STATUS_COMPLETE, phase, trackStart, trackId, bandStart, bandKey, bandsMigrated, tracksMigrated, null, signature)
                            db.setTransactionSuccessful()
                        } finally { db.endTransaction() }
                        budget = 0
                    }
                }
            }
            return status(context)
        } catch (e: Exception) {
            val site = e.stackTrace.firstOrNull { it.className.startsWith("de.pulselibre.") }
                ?.let { "@${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }.orEmpty()
            val message = e.javaClass.simpleName + site
            try {
                val state = readState(db)
                updateState(db, STATUS_FAILED, state.phase, state.trackStart, state.trackId, state.bandStart,
                    state.bandKey, state.bands, state.tracks, message, state.signature)
            } catch (_: Exception) { }
            return status(context)
        } finally {
            helper.close()
        }
    }

    fun syncPreferences(context: Context) {
        val lease = de.pulselibre.RestoreQuiescenceGate.beginWriter() ?: return
        try { syncPreferencesUnlocked(context) } catch (_: Exception) { } finally { lease.release() }
    }

    /** Caller must already hold the restore quiescence writer lease (or be inside restore). */
    fun syncPreferencesUnlocked(context: Context) {
        ActivityDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try { syncPreferencesInTransaction(context, db); db.setTransactionSuccessful() }
            finally { db.endTransaction() }
        }
    }

    private data class State(
        val status: String, val phase: String, val trackStart: Long, val trackId: Long,
        val bandStart: Long, val bandKey: String, val bands: Int, val tracks: Int,
        val error: String?, val signature: String?
    )

    private fun readState(db: SQLiteDatabase): State =
        db.rawQuery("""SELECT status,phase,track_cursor_start_ms,track_cursor_id,band_cursor_start_ms,
            band_cursor_key,migrated_bands,migrated_tracks,last_error,legacy_signature
            FROM ${ActivityDatabase.STATE} WHERE id=1""", null).use { c ->
            if (!c.moveToFirst()) {
                State(STATUS_PENDING, PHASE_TRACKS, -1, -1, -1, "", 0, 0, null, null)
            } else State(c.getString(0), c.getString(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getString(5),
                c.getInt(6), c.getInt(7), if (c.isNull(8)) null else c.getString(8), if (c.isNull(9)) null else c.getString(9))
        }

    private fun updateState(db: SQLiteDatabase, status: String, phase: String,
                            trackStart: Long, trackId: Long, bandStart: Long, bandKey: String,
                            bands: Int, tracks: Int, error: String?, signature: String?) {
        db.execSQL("""INSERT OR REPLACE INTO ${ActivityDatabase.STATE}
            (id,status,phase,track_cursor_start_ms,track_cursor_id,band_cursor_start_ms,band_cursor_key,
             migrated_bands,migrated_tracks,last_error,legacy_signature,updated_at_ms)
            VALUES(1,?,?,?,?,?,?,?,?,?,?,?)""",
            arrayOf<Any?>(status, phase, trackStart, trackId, bandStart, bandKey, bands, tracks, error, signature, System.currentTimeMillis()))
    }

    private fun legacyBands(context: Context): List<BandSession> =
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            DatabaseActivitiesReadPort.readBandSessions(db.writableDatabase)
                .sortedWith(compareBy<BandSession> { it.startMs }.thenBy { it.sessionKey })
        }

    private fun legacyBandsIfPresent(context: Context): List<BandSession> =
        if (!context.getDatabasePath(CirqaDatabase.DATABASE_NAME).isFile) emptyList() else legacyBands(context)

    private fun migrateSession(main: SQLiteDatabase, target: SQLiteDatabase, session: BandSession,
                               allSessions: List<BandSession>) {
        val extrasJson = JSONObject().apply { session.extras.forEach { (k, v) -> put(k, v) } }.toString()
        val sourceSha = session.sourceSha256
        val complete = sourceSha != null && session.sourceDeviceId.isNotBlank() && session.sourceRecordId.isNotBlank()
        var ambiguous = false
        target.putOrThrow(ActivityDatabase.BAND) {
            put("activity_key", session.sessionKey); put("legacy_key", session.legacyKey)
            put("start_ms", session.startMs); put("duration_s", session.durationSeconds); put("end_ms", session.endMs)
            put("avg_hr", session.avgHeartRate); put("max_hr", session.maxHeartRate); put("calories", session.calories)
            put("sport", session.sport); put("distance_m", session.distanceMeters); put("timer_s", session.timerSeconds)
            put("avg_speed_mps", session.avgSpeedMps); put("training_effect", session.trainingEffect)
            put("moving_s", session.movingSeconds); put("extras_json", extrasJson)
            put("source_device", session.sourceDeviceId); put("source_record", session.sourceRecordId)
            put("source_sha256", sourceSha)
            put("completeness", if (complete) "COMPLETE" else "PARTIAL")
            put("completeness_reason", if (complete) null else LEGACY_REASON)
            put("updated_at_ms", System.currentTimeMillis())
        }

        fun insertSeries(device: String, metric: String, unit: String, time: Long, value: Double,
                         source: String, quality: String?, sample: String, sha: String?, origin: String) {
            if (!value.isFinite()) return
            // Upsert only: a later main-data cleanup must not erase an already archived series.
            target.putOrThrow(ActivityDatabase.SERIES) {
                put("activity_key", session.sessionKey); put("metric", metric); put("unit", unit)
                put("measured_at_ms", time); put("value", value); put("source", source)
                put("quality", quality); put("device_id", device); put("sample_id", sample)
                put("source_sha256", sha); put("origin", origin)
            }
            if (metric.startsWith("lap_")) {
                target.putOrThrow(ActivityDatabase.LAPS) {
                    put("activity_key", session.sessionKey); put("at_ms", time); put("metric", metric)
                    put("value", value); put("device_id", device); put("source_sha256", sha)
                }
            }
        }

        fun overlappingAt(time: Long): Boolean = allSessions.any { other ->
            other.sessionKey != session.sessionKey &&
                other.sourceDeviceId == session.sourceDeviceId &&
                time >= other.startMs && time <= other.endMs
        }

        if (sourceSha != null) {
            main.rawQuery("""SELECT o.device_id,o.metric,o.unit,o.measured_at_ms,o.value,o.sample_id,p.quality
                FROM observations o JOIN fit_observation_provenance p
                  ON p.device_id=o.device_id AND p.metric=o.metric AND p.measured_at_ms=o.measured_at_ms AND p.sample_id=o.sample_id
                WHERE p.source_sha256=? AND o.device_id=?""",
                arrayOf(sourceSha, session.sourceDeviceId)).use { c ->
                while (c.moveToNext()) insertSeries(c.getString(0), c.getString(1), c.getString(2) ?: "",
                    c.getLong(3), c.getDouble(4), "FIT", c.getString(6), c.getString(5) ?: "", sourceSha, "observation")
            }
        } else {
            val device = session.sourceDeviceId
            // Session summary values belong to the exact start/device group of this session.
            main.rawQuery("""SELECT o.device_id,o.metric,o.unit,o.measured_at_ms,o.value,o.sample_id,p.quality
                FROM observations o LEFT JOIN fit_observation_provenance p
                  ON p.device_id=o.device_id AND p.metric=o.metric AND p.measured_at_ms=o.measured_at_ms AND p.sample_id=o.sample_id
                WHERE o.device_id=? AND o.measured_at_ms=? AND p.sample_id IS NULL
                  AND o.metric LIKE 'activity\_%' ESCAPE '\' ORDER BY o.metric,o.sample_id""",
                arrayOf(device, session.startMs.toString())).use { c ->
                while (c.moveToNext()) insertSeries(c.getString(0), c.getString(1), c.getString(2) ?: "",
                    c.getLong(3), c.getDouble(4), "OBSERVATION", c.getString(6), c.getString(5) ?: "", null, "observation")
            }
            // Laps inside the session window plus a small end slack (BandLaps.END_SLACK_MS).
            main.rawQuery("""SELECT o.device_id,o.metric,o.unit,o.measured_at_ms,o.value,o.sample_id,p.quality
                FROM observations o LEFT JOIN fit_observation_provenance p
                  ON p.device_id=o.device_id AND p.metric=o.metric AND p.measured_at_ms=o.measured_at_ms AND p.sample_id=o.sample_id
                WHERE o.device_id=? AND o.measured_at_ms>=? AND o.measured_at_ms<=? AND p.sample_id IS NULL
                  AND o.metric LIKE 'lap\_%' ESCAPE '\' ORDER BY o.measured_at_ms,o.metric,o.sample_id""",
                arrayOf(device, session.startMs.toString(), (session.endMs + BandLaps.END_SLACK_MS).toString())).use { c ->
                while (c.moveToNext()) {
                    val time = c.getLong(3)
                    if (overlappingAt(time)) {
                        ambiguous = true
                        continue
                    }
                    insertSeries(c.getString(0), c.getString(1), c.getString(2) ?: "",
                        time, c.getDouble(4), "OBSERVATION", c.getString(6), c.getString(5) ?: "", null, "observation")
                }
            }
            // Attributable observation series without FIT provenance, exact device and activity window only.
            main.rawQuery("""SELECT o.device_id,o.metric,o.unit,o.measured_at_ms,o.value,o.sample_id,p.quality
                FROM observations o LEFT JOIN fit_observation_provenance p
                  ON p.device_id=o.device_id AND p.metric=o.metric AND p.measured_at_ms=o.measured_at_ms AND p.sample_id=o.sample_id
                WHERE o.device_id=? AND o.measured_at_ms>=? AND o.measured_at_ms<=? AND p.sample_id IS NULL
                  AND o.metric IN ($ATTRIBUTABLE_SERIES_SQL) ORDER BY o.measured_at_ms,o.metric,o.sample_id""",
                arrayOf(device, session.startMs.toString(), session.endMs.toString())).use { c ->
                while (c.moveToNext()) {
                    val time = c.getLong(3)
                    if (overlappingAt(time)) {
                        ambiguous = true
                        continue
                    }
                    insertSeries(c.getString(0), c.getString(1), c.getString(2) ?: "",
                        time, c.getDouble(4), "OBSERVATION", c.getString(6), c.getString(5) ?: "", null, "observation")
                }
            }
        }
        if (session.sourceDeviceId.isNotBlank()) {
            try {
                main.rawQuery("""SELECT u.device_id,u.metric,u.unit,u.measured_at_ms,u.value,u.sample_id,
                        p.quality,p.source_sha256
                    FROM unified_measurements u
                    LEFT JOIN fit_observation_provenance p
                      ON p.sample_id=u.sample_id AND p.device_id=u.device_id
                     AND p.metric=u.metric AND p.measured_at_ms=u.measured_at_ms
                    WHERE u.origin='band' AND u.device_id=? AND u.display_duplicate=0
                      AND u.measured_at_ms>=? AND u.measured_at_ms<=?
                      AND u.metric IN ($ATTRIBUTABLE_SERIES_SQL)
                    ORDER BY u.measured_at_ms,u.metric,u.sample_id""",
                    arrayOf(session.sourceDeviceId, session.startMs.toString(), session.endMs.toString())).use { c ->
                    while (c.moveToNext()) {
                        val time = c.getLong(3)
                        val provenanceSha = if (c.isNull(7)) null else c.getString(7)
                        if (sourceSha != null) {
                            if (provenanceSha != null && provenanceSha != sourceSha) continue
                            if (provenanceSha == null && overlappingAt(time)) {
                                ambiguous = true
                                continue
                            }
                        } else {
                            if (provenanceSha != null) continue
                            if (overlappingAt(time)) {
                                ambiguous = true
                                continue
                            }
                        }
                        insertSeries(c.getString(0), c.getString(1), c.getString(2) ?: "",
                            time, c.getDouble(4), "BAND", null, c.getString(5) ?: "", null, "unified_band")
                    }
                }
            } catch (_: SQLiteException) { /* restored/legacy store without the projection table */ }
        }
        if (ambiguous && !complete) {
            target.execSQL("UPDATE ${ActivityDatabase.BAND} SET completeness_reason=? WHERE activity_key=?",
                arrayOf<Any>(LEGACY_REASON + AMBIGUOUS_SUFFIX, session.sessionKey))
        }
    }

    private fun migrateTrackHealth(main: SQLiteDatabase, target: SQLiteDatabase,
                                   session: PositionSession, points: List<PositionPoint>) {
        val key = ActivityKeys.trackKey(session.startMs)
        val end = session.endMs ?: points.maxOfOrNull { it.timeMs } ?: session.startMs
        val from = session.startMs - 60_000L
        val to = end + 60_000L
        fun insertSeries(device: String, metric: String, unit: String, time: Long, value: Double,
                         source: String, sample: String, origin: String) {
            if (!value.isFinite()) return
            target.putOrThrow(ActivityDatabase.SERIES) {
                put("activity_key", key); put("metric", metric); put("unit", unit)
                put("measured_at_ms", time); put("value", value); put("source", source)
                put("device_id", device); put("sample_id", sample); put("origin", origin)
            }
        }
        try {
            main.rawQuery("""SELECT device_id,metric,unit,measured_at_ms,value,sample_id,origin FROM unified_measurements
                WHERE display_duplicate=0 AND metric IN ('bpm','heart_rate','spo2','spo2_percent')
                  AND measured_at_ms>=? AND measured_at_ms<? ORDER BY measured_at_ms,metric,device_id,sample_id""",
                arrayOf(from.toString(), to.toString())).use { c ->
                while (c.moveToNext()) insertSeries(c.getString(0), c.getString(1), c.getString(2) ?: "",
                    c.getLong(3), c.getDouble(4), "UNIFIED_${(c.getString(6) ?: "").uppercase()}",
                    c.getString(5) ?: "", c.getString(6) ?: "")
            }
        } catch (_: SQLiteException) { /* restored/legacy store without the projection table */ }
        try {
            main.rawQuery("""SELECT device_id,metric,unit,measured_at_ms,value,sample_id FROM observations
                WHERE metric IN ('heart_rate','spo2') AND measured_at_ms>=? AND measured_at_ms<? ORDER BY measured_at_ms,metric,device_id,sample_id""",
                arrayOf(from.toString(), to.toString())).use { c ->
                while (c.moveToNext()) insertSeries(c.getString(0), c.getString(1), c.getString(2) ?: "",
                    c.getLong(3), c.getDouble(4), "OBSERVATION", c.getString(5) ?: "", "observation")
            }
        } catch (_: SQLiteException) { }
    }

    private fun syncPreferencesInTransaction(context: Context, db: SQLiteDatabase) {
        val types = ActivityTypeStore.all(context)
        val hidden = context.getSharedPreferences(ActivityKeys.STORE_ACTIVITY_HIDDEN, Context.MODE_PRIVATE).all
            .filterValues { it == true }.keys
        val saved = ActivitySavedStore.all(context)
        val places = context.getSharedPreferences(ActivityKeys.STORE_ACTIVITY_PLACES, Context.MODE_PRIVATE).all
            .mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
        val multi = context.getSharedPreferences(ActivityKeys.STORE_ACTIVITY_MULTI_PROFILE, Context.MODE_PRIVATE).all.mapNotNull { (k, v) ->
            @Suppress("UNCHECKED_CAST") (v as? Set<String>)?.let { k to JSONArray(it.sorted()).toString() }
        }.toMap()
        val keys = LinkedHashSet<String>().apply {
            addAll(types.keys); addAll(hidden); addAll(saved.keys); addAll(places.keys); addAll(multi.keys)
        }
        // Manual metadata is mirrored exactly; removed choices must not remain stale in the activity store.
        db.delete(ActivityDatabase.PREFERENCES, null, null)
        for (key in keys) {
            db.putOrThrow(ActivityDatabase.PREFERENCES) {
                put("activity_key", key); put("manual_sport", types[key]); put("hidden", if (key in hidden) 1 else 0)
                put("saved_json", saved[key]); put("places_json", places[key]); put("multi_profile_json", multi[key])
                put("updated_at_ms", System.currentTimeMillis())
            }
        }
    }

    private fun SQLiteDatabase.putOrThrow(table: String, block: android.content.ContentValues.() -> Unit) {
        val values = android.content.ContentValues().apply(block)
        if (insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE) == -1L) {
            throw SQLiteException("Speichern fehlgeschlagen: $table")
        }
    }

    private val MIGRATION_LOCK = Any()
}

private fun Cursor.nullableDouble(index: Int): Double? = if (isNull(index)) null else getDouble(index)

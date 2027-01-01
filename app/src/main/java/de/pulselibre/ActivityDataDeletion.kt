package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

/** Deletes a band activity only when its session observation proves one dedicated FIT activity source. */
internal object ActivityDataDeletion {
    internal data class Bucket(val table: String, val device: String, val metric: String, val unit: String,
        val tier: Int, val start: Long, val end: Long, val count: Long, val sum: Double,
        val min: Double, val max: Double, val first: Long?, val last: Long, val lastValue: Double, val version: Int)
    private const val TABLE = "deleted_activity_fit_sources"
    enum class Result {
        DELETED,
        MISSING_ACTIVITY_RECORD,
        MISSING_PROVENANCE,
        MULTIPLE_FIT_SOURCES,
        PARTIAL_PROVENANCE,
        SOURCE_TYPE_UNVERIFIED,
        /** Type not stored (parser fields off since #812) and the verified FIT original is missing or not checkable. */
        SOURCE_ORIGINAL_UNAVAILABLE,
        NOT_ACTIVITY_FIT,
        MULTIPLE_ACTIVITIES_IN_SOURCE,
        MISSING_SOURCE_RECORD,
        AGGREGATE_REQUIRES_REBUILD,
        ALREADY_DELETED,
        STORAGE_ERROR
    }

    fun ensureSchema(db: SQLiteDatabase) {
        if (db.hasUserTable(TABLE)) return
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE (source_sha256 TEXT PRIMARY KEY NOT NULL CHECK(length(source_sha256)=64))")
        }
    }

    fun isDeleted(db: SQLiteDatabase, sha: String): Boolean {
        ensureSchema(db)
        return db.rawQuery("SELECT 1 FROM $TABLE WHERE source_sha256=?", arrayOf(sha)).use { it.moveToFirst() }
    }

    fun sources(db: SQLiteDatabase): List<String> {
        ensureSchema(db)
        return db.rawQuery("SELECT source_sha256 FROM $TABLE ORDER BY source_sha256", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    fun restore(db: SQLiteDatabase, sha: String) {
        require(sha.matches(Regex("[0-9a-f]{64}")))
        ensureSchema(db)
        db.execSQL("INSERT OR IGNORE INTO $TABLE(source_sha256) VALUES(?)", arrayOf(sha))
        purgeRows(db, sha)
        DashboardTileStatisticsCache.invalidate()
    }

    fun clear(db: SQLiteDatabase) { ensureSchema(db); db.execSQL("DELETE FROM $TABLE") }

    fun delete(context: Context, db: SQLiteDatabase, sessionStartMs: Long): Result {
        ensureSchema(db)
        val sources = db.rawQuery("""SELECT DISTINCT p.source_sha256 FROM observations o
            JOIN fit_observation_provenance p ON p.device_id=o.device_id AND p.metric=o.metric
              AND p.measured_at_ms=o.measured_at_ms AND p.sample_id=o.sample_id
            WHERE o.metric='activity_duration' AND o.measured_at_ms=?""", arrayOf(sessionStartMs.toString())).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        val durationRows = db.rawQuery("SELECT COUNT(*) FROM observations WHERE metric='activity_duration' AND measured_at_ms=?",
            arrayOf(sessionStartMs.toString())).use { it.moveToFirst(); it.getLong(0) }
        if (durationRows == 0L) return Result.MISSING_ACTIVITY_RECORD
        if (sources.isEmpty()) return Result.MISSING_PROVENANCE
        if (sources.size != 1) return Result.MULTIPLE_FIT_SOURCES
        val sha = sources.single()
        // Older/restored stores can contain more than one session-duration row for the same
        // activity start. This is safe only when every such row has exact provenance to the
        // single candidate source. Keep refusing partial or mixed ownership.
        val linkedDurationRows = db.rawQuery("""SELECT COUNT(*) FROM observations o
            JOIN fit_observation_provenance p ON p.device_id=o.device_id AND p.metric=o.metric
              AND p.measured_at_ms=o.measured_at_ms AND p.sample_id=o.sample_id
            WHERE o.metric='activity_duration' AND o.measured_at_ms=? AND p.source_sha256=?""",
            arrayOf(sessionStartMs.toString(), sha)).use { it.moveToFirst(); it.getLong(0) }
        if (linkedDurationRows != durationRows) return Result.PARTIAL_PROVENANCE
        if (isDeleted(db, sha)) return Result.ALREADY_DELETED
        val verified = FitSelectiveRetention.verifiedSourceFileType(db, sha, FitStorageSettings.fitRoot(context))
        val sourceType = verified.type ?: return if (verified.evidence == FitSelectiveRetention.TypeEvidence.ORIGINAL_UNAVAILABLE)
            Result.SOURCE_ORIGINAL_UNAVAILABLE else Result.SOURCE_TYPE_UNVERIFIED
        if (sourceType != 4) return Result.NOT_ACTIVITY_FIT
        val sessionsInSource = db.rawQuery("""SELECT COUNT(DISTINCT o.measured_at_ms) FROM observations o
            JOIN fit_observation_provenance p ON p.device_id=o.device_id AND p.metric=o.metric
              AND p.measured_at_ms=o.measured_at_ms AND p.sample_id=o.sample_id
            WHERE o.metric='activity_duration' AND p.source_sha256=?""", arrayOf(sha)).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
        if (sessionsInSource != 1) return Result.MULTIPLE_ACTIVITIES_IN_SOURCE
        // A rollup may contain points from this activity mixed with other FIT sources. Until exact
        // subtraction/rebuild coverage is proven, keep the activity intact rather than leave its values
        // visible in stale summaries or erase other samples from the same bucket.
        ObservationRollups.ensureSchema(db)
        FineObservationRollups.ensureSchema(db)
        val fitDir = File(context.filesDir, "verified_fit")
        val file = File(fitDir, "$sha.fit")
        require(!java.nio.file.Files.isSymbolicLink(fitDir.toPath()) &&
            (!file.exists() || !java.nio.file.Files.isSymbolicLink(file.toPath()))) { "Activity FIT path is not a regular file" }
        val bytes = db.rawQuery("SELECT file_bytes FROM fit_sources WHERE source_sha256=?", arrayOf(sha)).use {
            if (it.moveToFirst()) it.getLong(0) else return Result.MISSING_SOURCE_RECORD
        }

        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
        db.beginTransaction()
        try {
            val buckets = affectedBuckets(db, sha)
            if (buckets.any { !isRebuildable(db, it) }) return Result.AGGREGATE_REQUIRES_REBUILD
            db.execSQL("INSERT OR IGNORE INTO $TABLE(source_sha256) VALUES(?)", arrayOf(sha))
            purgeRows(db, sha)
            buckets.forEach { rebuild(db, it) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        }
        DashboardTileStatisticsCache.invalidate()

        if (!fitDir.exists()) fitDir.mkdirs()
        val marker = File(fitDir, "$sha.fit.discarded")
        marker.writeText(bytes.toString())
        if (file.isFile) check(file.delete()) { "Could not remove activity FIT original" }
        return Result.DELETED
    }

    private fun affectedBuckets(db: SQLiteDatabase, sha: String): List<Bucket> =
        listOf(ObservationRollups.TABLE, FineObservationRollups.TABLE).flatMap { table ->
            val fine = table == FineObservationRollups.TABLE
            val tier = if (fine) "tier_minutes" else "tier_hours"
            val first = if (fine) "NULL" else "r.first_ms"
            db.rawQuery("""SELECT DISTINCT r.device_id,r.metric,r.unit,r.$tier,r.bucket_start_ms,r.bucket_end_ms,
                r.value_count,r.value_sum,r.value_min,r.value_max,$first,r.last_ms,r.last_value,r.aggregation_version
                FROM $table r JOIN observations o ON o.device_id=r.device_id AND o.metric=r.metric AND o.unit=r.unit
                  AND o.measured_at_ms>=r.bucket_start_ms AND o.measured_at_ms<r.bucket_end_ms
                JOIN fit_observation_provenance p ON p.device_id=o.device_id AND p.metric=o.metric
                  AND p.measured_at_ms=o.measured_at_ms AND p.sample_id=o.sample_id
                WHERE p.source_sha256=?""", arrayOf(sha)).use { c -> buildList {
                while (c.moveToNext()) add(Bucket(table,c.getString(0),c.getString(1),c.getString(2),c.getInt(3),
                    c.getLong(4),c.getLong(5),c.getLong(6),c.getDouble(7),c.getDouble(8),c.getDouble(9),
                    if (c.isNull(10)) null else c.getLong(10),c.getLong(11),c.getDouble(12),c.getInt(13)))
            } }
        }

    private fun values(db: SQLiteDatabase, b: Bucket): List<ObservationRollups.Value> =
        db.rawQuery("""SELECT measured_at_ms,value,sample_id FROM observations WHERE device_id=? AND metric=?
            AND unit=? AND measured_at_ms>=? AND measured_at_ms<? ORDER BY measured_at_ms,sample_id""",
            arrayOf(b.device,b.metric,b.unit,b.start.toString(),b.end.toString())).use { c ->
            buildList { while (c.moveToNext()) add(ObservationRollups.Value(c.getLong(0),c.getDouble(1),c.getString(2))) }
        }

    internal fun isRebuildable(db: SQLiteDatabase, b: Bucket): Boolean {
        if (b.start < ObservationRollups.rawCutoff(db) || FitRetentionLedger.frozen(db,b.device,b.metric,b.unit,b.start,b.end)) return false
        val rows = values(db,b)
        if (rows.isEmpty() || rows.size.toLong() != b.count || rows.any { !it.value.isFinite() }) return false
        val sum = rows.sumOf { it.value }
        val last = if (b.first == null) rows.maxWith(compareBy<ObservationRollups.Value> { it.ms }.thenBy { it.value }) else rows.last()
        return kotlin.math.abs(sum-b.sum) <= 1e-9 * maxOf(1.0,kotlin.math.abs(b.sum)) &&
            rows.minOf { it.value } == b.min && rows.maxOf { it.value } == b.max &&
            (b.first == null || rows.first().ms == b.first) && last.ms == b.last && last.value == b.lastValue
    }

    internal fun rebuild(db: SQLiteDatabase, b: Bucket) {
        val tierColumn = if (b.first == null) "tier_minutes" else "tier_hours"
        db.delete(b.table,"device_id=? AND metric=? AND unit=? AND $tierColumn=? AND bucket_start_ms=?",
            arrayOf(b.device,b.metric,b.unit,b.tier.toString(),b.start.toString()))
        val rows = values(db,b)
        if (rows.isEmpty()) return
        val last = if (b.first == null) rows.maxWith(compareBy<ObservationRollups.Value> { it.ms }.thenBy { it.value }) else rows.last()
        if (b.first == null) db.execSQL("""INSERT INTO ${FineObservationRollups.TABLE}
            (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any>(b.device,b.metric,b.unit,b.tier,b.start,b.end,rows.size,rows.sumOf { it.value },rows.minOf { it.value },rows.maxOf { it.value },last.ms,last.value,b.version))
        else db.execSQL("""INSERT INTO ${ObservationRollups.TABLE}
            (device_id,metric,unit,tier_hours,bucket_start_ms,bucket_end_ms,value_count,value_sum,value_min,value_max,first_ms,last_ms,last_value,aggregation_version,computed_at_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any>(b.device,b.metric,b.unit,b.tier,b.start,b.end,rows.size,rows.sumOf { it.value },rows.minOf { it.value },rows.maxOf { it.value },rows.first().ms,last.ms,last.value,b.version,System.currentTimeMillis()))
    }

    private fun purgeRows(db: SQLiteDatabase, sha: String) {
        db.execSQL("DELETE FROM observations WHERE sample_id IN (SELECT sample_id FROM fit_observation_provenance WHERE source_sha256=?)", arrayOf(sha))
        db.execSQL("DELETE FROM fit_review_candidates WHERE source_sha256=?", arrayOf(sha))
        val generations = db.rawQuery("SELECT generation_id FROM fit_decoder_generations WHERE source_sha256=?", arrayOf(sha))
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id IN (SELECT generation_id FROM fit_decoder_generations WHERE source_sha256=?)", arrayOf(sha))
        db.execSQL("DELETE FROM fit_generation_fields WHERE generation_id IN (SELECT generation_id FROM fit_decoder_generations WHERE source_sha256=?)", arrayOf(sha))
        generations.forEach { ObservationRollups.rehashGeneration(db, it) }
        db.execSQL("DELETE FROM downloaded_file_references WHERE content_sha256=?", arrayOf(sha))
        db.execSQL("DELETE FROM downloaded_files WHERE content_sha256=?", arrayOf(sha))
        // The caller holds a write transaction. Only the historical projection depends on FIT sources; the next
        // reader rebuilds it (refreshHistorical replaces both historical origins as a whole).
        UnifiedMeasurements.invalidateHistorical(db)
    }
}

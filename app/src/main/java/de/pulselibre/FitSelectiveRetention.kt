package de.pulselibre

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import de.pulselibre.datenaggregation.Bucket
import de.pulselibre.datenaggregation.Resolution
import de.pulselibre.datenaggregation.RetentionProof
import de.pulselibre.datenaggregation.RetentionSample
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject

/** FIT monitoring/daily-history metrics with a decoded file_id.type of 15/28/32, plus two 211 fields.
 * Activity-file type 4, sleep-file type 49, GPS, unknown metrics and other FIT owners are never candidates.
 * No global cutoff is advanced. Caller must hold the restore-aware writer lease. */
internal object FitSelectiveRetention {
    private val DAILY_HISTORY_FILE_TYPES = setOf(15, 28, 32)
    /** FIT values confirmed to belong to continuous daily history, not recorded activities or sleep. */
    val DAILY_HISTORY_FIELDS: Map<String,Set<Pair<Int,Int>>> = mapOf(
        "stress" to setOf(227 to 0),
        "spo2" to setOf(269 to 0),
        "respiration" to setOf(297 to 0),
        "hrv" to setOf(371 to 0),
        "skin_temperature_deviation" to setOf(398 to 1),
        "skin_temperature_7_day_deviation" to setOf(398 to 2)
    )
    val MONITORING_FIELDS = mapOf(
        "heart_rate" to 27,
        // Cumulative monitoring counters have explicit counter semantics in
        // ObservationRollups and are exported as their last value. Their full
        // samples and provenance remain certified in FitRetentionLedger.
        "active_calories" to 19,
        "active_time" to 4,
        "moderate_activity_minutes" to 33,
        "vigorous_activity_minutes" to 34,
        "monitoring_cycles" to 3
    )
    val METRICS = MONITORING_FIELDS.keys + DAILY_HISTORY_FIELDS.keys +
        setOf("resting_heart_rate", "current_day_resting_heart_rate")
    fun ownsField(metric: String, message: Int, field: Int): Boolean =
        MONITORING_FIELDS[metric]?.let { message == 55 && field == it } == true ||
            DAILY_HISTORY_FIELDS[metric]?.contains(message to field) == true
    private val monitoringFieldsSql = MONITORING_FIELDS.entries.joinToString(" OR ") { (metric, field) ->
        "(g.metric='${metric.replace("'", "''")}' AND g.field_number=$field)"
    }
    private val dailyHistoryFieldsSql = DAILY_HISTORY_FIELDS.entries.flatMap { (metric, fields) ->
        fields.map { (message, field) -> "(g.global_message_number=$message AND g.metric='${metric.replace("'", "''")}' AND g.field_number=$field)" }
    }.joinToString(" OR ")
    data class Series(val device: String, val metric: String, val unit: String)
    data class Outcome(val deleted: Int, val blocker: String?)
    private data class Candidate(val row: StoredFitGenerationObservation, val source: String,
                                 val decoder: String, val profile: String, val quality: String?)

    private fun args(series: Series, start: Long, end: Long) = arrayOf(series.device,series.metric,series.unit,start.toString(),end.toString())

    private fun qualityMetadata(db: SQLiteDatabase, row: StoredFitGenerationObservation, source: String,
                                decoder: String, profile: String): String? = db.rawQuery(
        """SELECT quality_status,measurement_mode,sensor_context,confidence,raw_status_code,timestamp_origin,source_kind,
            source_sha256,record_ordinal,global_message_number,field_number,decoder_version,profile_version,stored_at_ms
            FROM observation_quality WHERE device_id=? AND metric=? AND measured_at_ms=? AND sample_id=?""",
        arrayOf(row.deviceId,row.metric,row.measuredAtEpochMillis.toString(),row.sampleId)).use { c ->
        // Some installations created the optional quality projection before
        // rows were imported. Core ownership remains independently proven by
        // fit_observation_provenance and the immutable generation below.
        if (!c.moveToFirst()) return@use "{}"
        if (c.getString(c.getColumnIndexOrThrow("source_kind")) != "FIT" ||
            c.getString(c.getColumnIndexOrThrow("source_sha256")) != source ||
            c.getInt(c.getColumnIndexOrThrow("record_ordinal")) != row.recordOrdinal ||
            c.getInt(c.getColumnIndexOrThrow("global_message_number")) != row.globalMessageNumber ||
            c.getInt(c.getColumnIndexOrThrow("field_number")) != row.fieldNumber ||
            c.getString(c.getColumnIndexOrThrow("decoder_version")) != decoder ||
            c.getString(c.getColumnIndexOrThrow("profile_version")) != profile ||
            c.getString(c.getColumnIndexOrThrow("timestamp_origin")) != row.timestampOrigin) return@use null
        val json = JSONObject()
        for (i in 0 until c.columnCount) json.put(c.getColumnName(i), when (c.getType(i)) {
            Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
            Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
            Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
            else -> c.getString(i)
        })
        json.toString()
    }

    private fun readCandidates(db: SQLiteDatabase, series: Series, start: Long, end: Long): List<Candidate> = db.rawQuery("""
        SELECT g.generation_id,g.sample_id,g.device_id,g.metric,g.measured_at_ms,g.value,g.unit,g.received_at_ms,
            g.record_ordinal,g.global_message_number,g.field_number,g.quality,g.timestamp_origin,
            p.source_sha256,d.decoder_version,d.profile_version
        FROM observations o JOIN fit_observation_provenance p ON p.sample_id=o.sample_id
            AND p.device_id=o.device_id AND p.metric=o.metric AND p.measured_at_ms=o.measured_at_ms
        JOIN fit_active_generations a ON a.source_sha256=p.source_sha256
        JOIN fit_decoder_generations d ON d.generation_id=a.generation_id AND d.source_sha256=p.source_sha256
        JOIN fit_sources s ON s.source_sha256=p.source_sha256
        JOIN fit_generation_observations g ON g.generation_id=a.generation_id AND g.sample_id=o.sample_id
        WHERE o.device_id=? AND o.metric=? AND o.unit=? AND o.measured_at_ms>=? AND o.measured_at_ms<?
          AND g.device_id=o.device_id AND g.metric=o.metric AND g.unit=o.unit AND g.measured_at_ms=o.measured_at_ms
          AND g.value=o.value AND g.record_ordinal=p.record_ordinal AND g.global_message_number=p.global_message_number
          AND g.field_number=p.field_number AND g.quality=p.quality AND p.decoder_version=d.decoder_version
          AND ((g.global_message_number=55 AND ($monitoringFieldsSql)) OR
               ($dailyHistoryFieldsSql) OR
               (g.metric='resting_heart_rate' AND g.global_message_number=211 AND g.field_number=0) OR
               (g.metric='current_day_resting_heart_rate' AND g.global_message_number=211 AND g.field_number=1))
          AND g.quality='PROFILE_VALID'
          AND (SELECT COUNT(*) FROM fit_generation_observations x WHERE x.sample_id=o.sample_id)=1
        ORDER BY o.measured_at_ms,o.sample_id""", args(series,start,end)).use { c ->
        val sourceTypes = mutableMapOf<String,Int?>()
        buildList { while (c.moveToNext()) {
            val row=StoredFitGenerationObservation(c.getString(0),c.getString(1),c.getString(2),c.getString(3),c.getLong(4),
                c.getDouble(5),c.getString(6),if(c.isNull(7)) null else c.getLong(7),c.getInt(8),c.getInt(9),c.getInt(10),c.getString(11),c.getString(12))
            val source=c.getString(13); val decoder=c.getString(14); val profile=c.getString(15)
            val sourceType = if (sourceTypes.containsKey(source)) sourceTypes[source]
                else sourceFileType(db,source).also { sourceTypes[source]=it }
            if (sourceType in DAILY_HISTORY_FILE_TYPES) {
                add(Candidate(row,source,decoder,profile,qualityMetadata(db,row,source,decoder,profile)))
            }
        } }
    }

    /** FIT file-id.type (global 0, field 0) proves this source is a continuous daily-history file.
     * Missing, malformed, duplicate, sleep, and activity file types all fail closed. */
    internal fun sourceFileType(db: SQLiteDatabase, source: String): Int? = db.rawQuery("""
        SELECT f.base_type_code,f.field_size,f.raw_bytes FROM fit_active_generations a
        JOIN fit_generation_fields f ON f.generation_id=a.generation_id
        WHERE a.source_sha256=? AND f.global_message_number=0 AND f.field_kind='STANDARD' AND f.field_number=0
    """, arrayOf(source)).use { c ->
        if (!c.moveToFirst()) return@use null
        if (c.isNull(0) || c.isNull(1) || c.isNull(2) ||
            c.getInt(0) != 0 || c.getInt(1) != 1 || c.getBlob(2).size != 1) return@use null
        val type = c.getBlob(2)[0].toInt() and 0xff
        if (c.moveToNext()) return@use null
        type.takeIf { it != INVALID_ENUM }
    }

    /** FIT enum "invalid" (0xFF): never a verified file type. */
    private const val INVALID_ENUM = 0xff

    /** Where a verified file-id.type came from, or why none could be verified (diagnostics only, no values). */
    enum class TypeEvidence { STORED_FIELD, VERIFIED_ORIGINAL, NO_ACTIVE_GENERATION, STORED_FIELD_INVALID, ORIGINAL_UNAVAILABLE, ORIGINAL_INVALID }
    data class VerifiedFileType(val type: Int?, val evidence: TypeEvidence)

    /** Same strict rule as the stored check, applied to decoded fields: exactly one valid uint8 enum file-id.type. */
    internal fun fileTypeFromDecodedFields(fields: List<FitHistoricalObservations.DecodedField>): Int? {
        val candidates = fields.filter { it.globalMessageNumber == 0 && it.fieldKind == "STANDARD" && it.fieldNumber == 0 }
        val field = candidates.singleOrNull() ?: return null
        if (field.baseTypeCode != 0 || field.fieldSize != 1 || field.rawBytes.size != 1) return null
        return (field.rawBytes[0].toInt() and 0xff).takeIf { it != INVALID_ENUM }
    }

    /**
     * #859: since #812 parser fields are stored only on request (default off), so most decoder generations carry no
     * `fit_generation_fields` rows at all and the stored file-id.type is missing for a legitimate reason. Then the type is
     * read from the archived original instead – only from `verified_fit/<sha>.fit` whose SHA-256 equals [source] – with
     * the same strict rule. Present-but-invalid stored rows are never overridden. Requires an active decoder generation.
     */
    internal fun verifiedSourceFileType(db: SQLiteDatabase, source: String, fitRoot: java.io.File?): VerifiedFileType {
        val active = db.rawQuery("SELECT COUNT(*) FROM fit_active_generations WHERE source_sha256=?", arrayOf(source))
            .use { it.moveToFirst() && it.getInt(0) == 1 }
        if (!active) return VerifiedFileType(null, TypeEvidence.NO_ACTIVE_GENERATION)
        val storedRows = db.rawQuery("""SELECT COUNT(*) FROM fit_active_generations a
            JOIN fit_generation_fields f ON f.generation_id=a.generation_id
            WHERE a.source_sha256=? AND f.global_message_number=0 AND f.field_kind='STANDARD' AND f.field_number=0""",
            arrayOf(source)).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        if (storedRows > 0) {
            val stored = sourceFileType(db, source)
            return VerifiedFileType(stored, if (stored != null) TypeEvidence.STORED_FIELD else TypeEvidence.STORED_FIELD_INVALID)
        }
        if (fitRoot == null || !source.matches(Regex("[0-9a-f]{64}"))) return VerifiedFileType(null, TypeEvidence.ORIGINAL_UNAVAILABLE)
        val file = java.io.File(fitRoot, "$source.fit")
        val bytes = try { if (file.isFile && file.length() in 1..MAX_ORIGINAL_BYTES) file.readBytes() else null } catch (_: java.io.IOException) { null }
            ?: return VerifiedFileType(null, TypeEvidence.ORIGINAL_UNAVAILABLE)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        if (digest != source) return VerifiedFileType(null, TypeEvidence.ORIGINAL_UNAVAILABLE)
        val decoded = try { FitHistoricalObservations.decode(bytes) } catch (_: Exception) { null }
        val type = decoded?.let { fileTypeFromDecodedFields(it.decodedFields) }
        return VerifiedFileType(type, if (type != null) TypeEvidence.VERIFIED_ORIGINAL else TypeEvidence.ORIGINAL_INVALID)
    }

    private const val MAX_ORIGINAL_BYTES = 64L * 1024 * 1024

    fun isDailyHistorySource(db: SQLiteDatabase, source: String): Boolean =
        sourceFileType(db, source) in DAILY_HISTORY_FILE_TYPES

    private fun stored(db: SQLiteDatabase, series: Series, start: Long, end: Long): Map<Resolution,List<Bucket>> {
        val result = mutableMapOf<Resolution,List<Bucket>>()
        for ((tier,hours) in listOf(Resolution.HOUR to 1,Resolution.THREE_HOURS to 3,Resolution.DAY to 24)) {
            result[tier] = db.rawQuery("""SELECT bucket_start_ms,bucket_end_ms,value_count,value_sum,value_min,value_max,last_ms,last_value
                FROM ${ObservationRollups.TABLE} WHERE device_id=? AND metric=? AND unit=? AND bucket_start_ms<? AND bucket_end_ms>? AND tier_hours=?""",
                arrayOf(series.device,series.metric,series.unit,end.toString(),start.toString(),hours.toString())).use { c ->
                buildList { while(c.moveToNext()) add(Bucket(Instant.ofEpochMilli(c.getLong(0)),Instant.ofEpochMilli(c.getLong(1)),
                    c.getLong(2),c.getDouble(3),c.getDouble(4),c.getDouble(5),Instant.ofEpochMilli(c.getLong(6)),c.getDouble(7))) }
            }
        }
        val fine = FineObservationRollups.displayRows(db,start,end).filter { it.deviceId==series.device && it.metric==series.metric && it.unit==series.unit }
        for(tier in listOf(Resolution.FIVE_MINUTES,Resolution.FIFTEEN_MINUTES)) result[tier]=fine.filter { it.resolutionMinutes==tier.minutes }.map { it.statistics() }
        return result
    }

    /** Atomic single series-day compaction. Production callers must hold the restore-aware
     * writer lease; the proof and replay ledger must pass before any raw row is removed. */
    fun compactDay(db: SQLiteDatabase, series: Series, start: Long, end: Long, now: Long, zone: ZoneId,
                   settings: AggregationPreferences.Settings, authorized: Boolean): Outcome {
        if (!authorized || settings.rawDays == 0 || series.metric !in METRICS) return Outcome(0,"protected or unauthorized")
        val cutoff = de.pulselibre.datenaggregation.RetentionPolicy.calendarCutoff(Instant.ofEpochMilli(now), settings.rawDays, zone)
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
        db.beginTransaction()
        try {
            ObservationRollups.ensureSchema(db)
            FitRetentionLedger.ensureSchema(db)
            // Preserve all individual readings in any day intersecting an existing band activity.
            // Compaction certificates cover complete series-days, so partial-day deletion is unsafe.
            val activityOverlap = db.rawQuery("""SELECT 1 FROM observations
                WHERE metric='activity_duration' AND measured_at_ms<?
                AND (value<=0 OR unit!='s' OR measured_at_ms + value * 1000 >= ?) LIMIT 1""",
                arrayOf(end.toString(),start.toString())).use { it.moveToFirst() }
            if (activityOverlap) return Outcome(0,"protected activity window")
            if (start < ObservationRollups.rawCutoff(db) || FitRetentionLedger.frozen(db,series.device,series.metric,series.unit,start,end)) return Outcome(0,"historical coverage uncertain")
            val candidates=readCandidates(db,series,start,end)
            val rawCount=db.rawQuery("SELECT COUNT(*) FROM observations WHERE device_id=? AND metric=? AND unit=? AND measured_at_ms>=? AND measured_at_ms<?",args(series,start,end)).use { it.moveToFirst();it.getLong(0) }
            val activeCount=db.rawQuery("""SELECT COUNT(*) FROM fit_generation_observations g JOIN fit_active_generations a ON a.generation_id=g.generation_id
                WHERE g.device_id=? AND g.metric=? AND g.unit=? AND g.measured_at_ms>=? AND g.measured_at_ms<?""",args(series,start,end)).use { it.moveToFirst();it.getLong(0) }
            if (rawCount!=candidates.size.toLong() || activeCount!=rawCount || candidates.any { it.quality==null }) return Outcome(0,"unproven or protected source rows")
            val stored=stored(db,series,start,end)
            val proof=RetentionProof.verify(candidates.map { RetentionSample(it.row.sampleId,Instant.ofEpochMilli(it.row.measuredAtEpochMillis),it.row.value,
                RetentionSample.Ownership.MONITORING,true) },Instant.ofEpochMilli(start),Instant.ofEpochMilli(end),Instant.ofEpochMilli(now),zone,cutoff,settings.tiers,stored)
            if (!proof.eligible) return Outcome(0,proof.blocker?.name)
            val day=stored[Resolution.DAY].orEmpty().singleOrNull { it.start.toEpochMilli()==start && it.end.toEpochMilli()==end }
                ?: return Outcome(0,"permanent daily certificate missing")
            val certificate=FitRetentionLedger.Coverage(day.count,day.sum,day.minimum,day.maximum,
                day.lastTime.toEpochMilli(),day.lastValue,FitRetentionLedger.digestIdentities(candidates.map {
                    it.row.sampleId to FitDecoderGeneration.outputDigest(listOf(it.row))
                }))
            for(c in candidates) {
                val r=c.row
                FitRetentionLedger.insert(db,FitRetentionLedger.Entry(r.generationId,c.source,r.sampleId,r.deviceId,r.metric,r.unit,r.measuredAtEpochMillis,
                    start,end,FitDecoderGeneration.outputDigest(listOf(r)),r.recordOrdinal,r.globalMessageNumber,r.fieldNumber,c.decoder,c.profile,r.timestampOrigin,r.quality,requireNotNull(c.quality),certificate))
                removeReviewCandidate(db, r, c.source)
                check(db.delete("fit_generation_observations","generation_id=? AND sample_id=?",arrayOf(r.generationId,r.sampleId))==1)
                check(db.delete("observations","device_id=? AND metric=? AND measured_at_ms=? AND sample_id=?",arrayOf(r.deviceId,r.metric,r.measuredAtEpochMillis.toString(),r.sampleId))==1)
            }
            for(g in candidates.map { it.row.generationId }.distinct()) ObservationRollups.rehashGeneration(db,g)
            db.setTransactionSuccessful()
            if (candidates.isNotEmpty()) DashboardTileStatisticsCache.invalidate()
            return Outcome(candidates.size,null)
        } finally { db.endTransaction() }
        }
    }

    /** Candidates share the canonical observation's stable sample id; retaining one after compaction
     * would make it appear as an untrusted orphan in capture inventory. */
    private fun removeReviewCandidate(db: SQLiteDatabase, row: StoredFitGenerationObservation, source: String) {
        db.rawQuery("""SELECT device_id,metric,measured_at_ms,value,unit,source_sha256,record_ordinal,
            global_message_number,field_number,quality,timestamp_origin FROM fit_review_candidates WHERE sample_id=?""",
            arrayOf(row.sampleId)).use { c ->
            if (!c.moveToFirst()) return
            val candidateUnitMatches = c.getString(4) == row.unit ||
                (row.metric == "stress" && c.getString(4) == "profile_raw" && row.unit == "device_scale")
            val candidateValue = if (row.metric == "monitoring_cycles") row.value * 2.0 else row.value
            check(c.getString(0) == row.deviceId && c.getString(1) == row.metric &&
                !c.isNull(2) && c.getLong(2) == row.measuredAtEpochMillis &&
                c.getDouble(3).toBits() == candidateValue.toBits() && candidateUnitMatches &&
                c.getString(5) == source && c.getInt(6) == row.recordOrdinal &&
                c.getInt(7) == row.globalMessageNumber && c.getInt(8) == row.fieldNumber &&
                c.getString(9) == "UNTRUSTED_PROFILE_CANDIDATE" && c.getString(10) == row.timestampOrigin) {
                "FIT review candidate conflicts with compacted observation"
            }
        }
        check(db.delete("fit_review_candidates", "sample_id=?", arrayOf(row.sampleId)) == 1) {
            "FIT review candidate disappeared during compaction"
        }
    }
}

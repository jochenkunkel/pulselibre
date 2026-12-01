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

/** FIT global-message-55 monitoring metrics and the two dedicated 211 resting-pulse fields only.
 * Activity-file records, sleep, GPS, unknown metrics and other FIT owners are never candidates.
 * No global cutoff is advanced. Caller must hold the restore-aware writer lease. */
internal object FitSelectiveRetention {
    val MONITORING_FIELDS = mapOf(
        "heart_rate" to 27
    )
    val METRICS = MONITORING_FIELDS.keys + setOf("resting_heart_rate", "current_day_resting_heart_rate")
    private val monitoringFieldsSql = MONITORING_FIELDS.entries.joinToString(" OR ") { (metric, field) ->
        "(g.metric='${metric.replace("'", "''")}' AND g.field_number=$field)"
    }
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
               (g.metric='resting_heart_rate' AND g.global_message_number=211 AND g.field_number=0) OR
               (g.metric='current_day_resting_heart_rate' AND g.global_message_number=211 AND g.field_number=1))
          AND g.quality='PROFILE_VALID'
          AND (SELECT COUNT(*) FROM fit_generation_observations x WHERE x.sample_id=o.sample_id)=1
        ORDER BY o.measured_at_ms,o.sample_id""", args(series,start,end)).use { c ->
        buildList { while (c.moveToNext()) {
            val row=StoredFitGenerationObservation(c.getString(0),c.getString(1),c.getString(2),c.getString(3),c.getLong(4),
                c.getDouble(5),c.getString(6),if(c.isNull(7)) null else c.getLong(7),c.getInt(8),c.getInt(9),c.getInt(10),c.getString(11),c.getString(12))
            val source=c.getString(13); val decoder=c.getString(14); val profile=c.getString(15)
            add(Candidate(row,source,decoder,profile,qualityMetadata(db,row,source,decoder,profile)))
        } }
    }

    private fun stored(dAND o.metric=? AND o.unit=? AND o.measured_at_ms>=? AND o.measured_at_ms<?
          AND g.device_id=o.device_id AND g.metric=o.metric AND g.unit=o.unit AND g.measured_at_ms=o.measured_at_ms
          AND g.value=o.value AND g.record_ordinal=p.record_ordinal AND g.global_message_number=p.global_message_number
          AND g.field_number=p.field_number AND g.quality=p.quality AND p.decoder_version=d.decoder_version
          AND ((g.global_message_number=55 AND ($monitoringFieldsSql)) OR
               (g.metric='resting_heart_rate' AND g.global_message_number=211 AND g.field_number=0) OR
               (g.metric='current_day_resting_heart_rate' AND g.global_message_number=211 AND g.field_number=1))
          AND g.quality='PROFILE_VALID'
          AND (SELECT COUNT(*) FROM fit_generation_observations x WHERE x.sample_id=o.sample_id)=1
        ORDER BY o.measured_at_ms,o.sample_id""", args(series,start,end)).use { c ->
        buildList { while (c.moveToNext()) {
            val row=StoredFitGenerationObservation(c.getString(0),c.getString(1),c.getString(2),c.getString(3),c.getLong(4),
                c.getDouble(5),c.getString(6),if(c.isNull(7)) null else c.getLong(7),c.getInt(8),c.getInt(9),c.getInt(10),c.getString(11),c.getString(12))
            val source=c.getString(13); val decoder=c.getString(14); val profile=c.getString(15)
            add(Candidate(row,source,decoder,profile,qualityMetadata(db,row,source,decoder,profile)))
        } }
    }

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
        val cutoff = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().minusDays(settings.rawDays.toLong()).atStartOfDay(zone).toInstant()
        db.beginTransaction()
        try {
            ObservationRollups.ensureSchema(db)
            FitRetentionLedger.ensureSchema(db)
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
                    start,end,FitDecoderGeneration.outputDigest(listOf(r)),r.recordOrdinal,r.globalMessageNumber,r.fieldNumber,c.decoder,c.profile,r.timestampOrigin,r.quality,requireNotNull(c.quality),ce
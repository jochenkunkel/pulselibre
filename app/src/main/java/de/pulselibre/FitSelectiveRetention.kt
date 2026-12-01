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

/** Narrow initial contract: ordinary monitoring counters/resting pulse only.
 * Activity pulse, oxygen, speed, distance, sleep and unknown owners are never candidates.
 * No global cutoff is advanced. Caller must hold the restore-aware writer lease. */
internal object FitSelectiveRetention {
    val METRICS = setOf("resting_heart_rate", "current_day_resting_heart_rate", "monitoring_cycles")
    data class Series(val device: String, val metric: String, val unit: String)
    data class Outcome(val deleted: Int, val blocker: String?)
    private data class Candidate(val row: StoredFitGenerationObservation, val source: String,
                                 val decoder: String, val profile: String, val quality: String)

    private fun args(series: Series, start: Long, end: Long) = arrayOf(series.device,series.metric,series.unit,start.toString(),end.toString())

    private fun qualityMetadata(db: SQLiteDatabase, row: StoredFitGenerationObservation): String = db.rawQuery(
        """SELECT quality_status,measurement_mode,sensor_context,confidence,raw_status_code,timestamp_origin,source_kind,
            source_sha256,record_ordinal,global_message_number,field_number,decoder_version,profile_version,stored_at_ms
            FROM observation_quality WHERE device_id=? AND metric=? AND measured_at_ms=? AND sample_id=?""",
        arrayOf(row.deviceId,row.metric,row.measuredAtEpochMillis.toString(),row.sampleId)).use { c ->
        val json = JSONObject()
        if (c.moveToFirst()) for (i in 0 until c.columnCount) json.put(c.getColumnName(i), when (c.getType(i)) {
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
        JOIN fit_generation_observations g ON g.generation_id=a.generation_id AND g.sample_id=o.sample_id
        WHERE o.device_id=? AND o.metric=? AND o.unit=? AND o.measured_at_ms>=? AND o.measured_at_ms<?
          AND g.device_id=o.device_id AND g.metric=o.metric AND g.unit=o.unit AND g.measured_at_ms=o.measured_at_ms
          AND g.value=o.value AND g.record_ordinal=p.record_ordinal AND g.global_message_number=p.global_message_number
          AND g.field_number=p.field_number AND g.quality=p.quality AND p.decoder_version=d.decoder_version
          AND g.global_message_number=55 AND g.quality='PROFILE_VALID'
          AND (SELECT COUNT(*) FROM fit_generation_observations x WHERE x.sample_id=o.sample_id)=1
        ORDER BY o.measured_at_ms,o.sample_id""", args(series,start,end)).use { c ->
        buildList { while (c.moveToNext()) {
            val row=StoredFitGenerationObservation(c.getString(0),c.getString(1),c.getString(2),c.getString(3),c.getLong(4),
                c.getDouble(5),c.getString(6),if(c.isNull(7)) null else c.getLong(7),c.getInt(8),c.getInt(9),c.getInt(10),c.getString(11),c.getString(12))
            add(Candidate(row,c.getString(13),c.getString(14),c.getString(15),qualityMetadata(db,row)))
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

    /** Explicitly authorized single series-day transaction. No production scheduler calls this
     * until its backup/replay/consumer contract has passed the integration release gate. */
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
            if (rawCount!=candidates.size.toLong() || activeCount!=rawCount) return Outcome(0,"unproven or protected source rows")
            val proof=RetentionProof.verify(candidates.map { RetentionSample(it.row.sampleId,Instant.ofEpochMilli(it.row.measuredAtEpochMillis),it.row.value,
                RetentionSample.Ownership.MONITORING,true) },Instant.ofEpochMilli(start),Instant.ofEpochMilli(end),Instant.ofEpochMilli(now),zone,cutoff,settings.tiers,stored(db,series,start,end))
            if (!proof.eligible) return Outcome(0,proof.blocker?.name)
            for(c in candidates) {
                val r=c.row
                FitRetentionLedger.insert(db,FitRetentionLedger.Entry(r.generationId,c.source,r.sampleId,r.deviceId,r.metric,r.unit,r.measuredAtEpochMillis,
                    start,end,FitDecoderGeneration.outputDigest(listOf(r)),r.recordOrdinal,r.globalMessageNumber,r.fieldNumber,c.decoder,c.profile,r.timestampOrigin,r.quality,c.quality))
                check(db.delete("fit_generation_observations","generation_id=? AND sample_id=?",arrayOf(r.generationId,r.sampleId))==1)
                check(db.delete("observations","device_id=? AND metric=? AND measured_at_ms=? AND sample_id=?",arrayOf(r.deviceId,r.metric,r.measuredAtEpochMillis.toString(),r.sampleId))==1)
            }
            for(g in candidates.map { it.row.generationId }.distinct()) ObservationRollups.rehashGeneration(db,g)
            db.setTransactionSuccessful()
            return Outcome(candidates.size,null)
        } finally { db.endTransaction() }
    }
}

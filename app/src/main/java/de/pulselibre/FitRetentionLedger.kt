package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import org.json.JSONArray
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** Durable, independent provenance for selectively compacted FIT rows. It deliberately
 * has no foreign key to the disposable raw observation or generation observation. */
internal object FitRetentionLedger {
    const val TABLE = "fit_retention_ledger"
    private val hash = Regex("[0-9a-f]{64}")

    data class Coverage(val count: Long, val sum: Double, val minimum: Double, val maximum: Double,
                        val lastMs: Long, val lastValue: Double, val identityDigest: String) {
        init {
            require(count > 0 && sum.isFinite() && minimum.isFinite() && maximum.isFinite() &&
                minimum <= maximum && lastMs >= 0 && lastValue.isFinite() && hash.matches(identityDigest))
        }
    }

    data class Entry(val generation: String, val source: String, val sample: String,
        val device: String, val metric: String, val unit: String, val measured: Long,
        val start: Long, val end: Long, val digest: String, val record: Int, val message: Int,
        val field: Int, val decoder: String, val profile: String, val timestampOrigin: String,
        val quality: String, val qualityMetadata: String, val coverage: Coverage) {
        init {
            require(hash.matches(generation) && hash.matches(source) && hash.matches(digest))
            require(sample.isNotBlank() && sample.length <= 512 && device.isNotBlank() && metric.isNotBlank() && unit.isNotBlank())
            require(start >= 0 && end > start && measured in start until end && record >= 0 && field >= 0)
            val knownMonitoring = FitSelectiveRetention.ownsField(metric, message, field)
            val knownRestingSummary = message == 211 &&
                (metric == "resting_heart_rate" && field == 0 || metric == "current_day_resting_heart_rate" && field == 1)
            require(quality == "PROFILE_VALID" && (knownMonitoring || knownRestingSummary))
            require(timestampOrigin in setOf("DIRECT", "RECONSTRUCTED_TS16", "RECONSTRUCTED_COMPRESSED", "UNKNOWN"))
            require(decoder.isNotBlank() && profile.isNotBlank() && qualityMetadata.length <= 16384)
            require(coverage.lastMs in start until end && coverage.lastValue in coverage.minimum..coverage.maximum)
            JSONObject(qualityMetadata)
        }
        fun json() = JSONObject().put("k", "t").put("generation", generation).put("source", source)
            .put("sample", sample).put("device", device).put("metric", metric).put("unit", unit)
            .put("measured", measured).put("start", start).put("end", end).put("digest", digest)
            .put("record", record).put("message", message).put("field", field).put("decoder", decoder)
            .put("profile", profile).put("timestampOrigin", timestampOrigin).put("quality", quality)
            .put("qualityMetadata", JSONObject(qualityMetadata))
            .put("coverageCount", coverage.count).put("coverageSum", coverage.sum)
            .put("coverageMin", coverage.minimum).put("coverageMax", coverage.maximum)
            .put("coverageLastMs", coverage.lastMs).put("coverageLastValue", coverage.lastValue)
            .put("coverageIdentityDigest", coverage.identityDigest)
    }
    data class ReviewIdentity(val source: String, val record: Int, val message: Int, val field: Int)

    fun parse(o: JSONObject): Entry {
        require(o.has("coverageCount") && o.has("coverageIdentityDigest")) {
            "Compacted FIT backup is missing its coverage certificate"
        }
        return Entry(o.getString("generation"), o.getString("source"), o.getString("sample"),
            o.getString("device"), o.getString("metric"), o.getString("unit"), o.getLong("measured"),
            o.getLong("start"), o.getLong("end"), o.getString("digest"), o.getInt("record"), o.getInt("message"),
            o.getInt("field"), o.getString("decoder"), o.getString("profile"), o.getString("timestampOrigin"),
            o.getString("quality"), o.getJSONObject("qualityMetadata").toString(),
            Coverage(o.getLong("coverageCount"),o.getDouble("coverageSum"),o.getDouble("coverageMin"),
                o.getDouble("coverageMax"),o.getLong("coverageLastMs"),o.getDouble("coverageLastValue"),
                o.getString("coverageIdentityDigest")))
    }

    fun identityDigest(entries: Collection<Entry>): String {
        return digestIdentities(entries.map { it.sample to it.digest })
    }

    fun digestIdentities(identities: Collection<Pair<String,String>>): String {
        val payload = JSONArray()
        identities.sortedBy { it.first }.forEach { payload.put(JSONArray().put(it.first).put(it.second)) }
        return MessageDigest.getInstance("SHA-256").digest(payload.toString().toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun ensureSchema(db: SQLiteDatabase) {
        if (db.hasUserTable(TABLE) && db.hasUserColumn(TABLE, "source_sha256") &&
            db.hasUserIndex("${TABLE}_series") && db.hasUserIndex("${TABLE}_source")) return
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
                generation_id TEXT NOT NULL, sample_id TEXT NOT NULL, device_id TEXT NOT NULL,
                metric TEXT NOT NULL, unit TEXT NOT NULL, day_start_ms INTEGER NOT NULL, day_end_ms INTEGER NOT NULL,
                source_sha256 TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(generation_id,sample_id))""")
            val hasSource = db.hasUserColumn(TABLE, "source_sha256")
            if (!hasSource) {
                // Migrate early #859 ledgers without losing their JSON-proven source identity.
                db.execSQL("ALTER TABLE $TABLE ADD COLUMN source_sha256 TEXT")
            }
            val missingSources = db.rawQuery("SELECT rowid,payload FROM $TABLE WHERE source_sha256 IS NULL", null).use { c ->
                buildList {
                    while (c.moveToNext()) add(c.getLong(0) to JSONObject(c.getString(1)).getString("source"))
                }
            }
            missingSources.forEach { (rowId, source) ->
                db.execSQL("UPDATE $TABLE SET source_sha256=? WHERE rowid=?", arrayOf<Any>(source, rowId))
            }
            check(!db.rawQuery("SELECT 1 FROM $TABLE WHERE source_sha256 IS NULL OR length(source_sha256) != 64 LIMIT 1", null)
                .use { it.moveToFirst() }) { "FIT retention ledger contains an invalid source identity" }
            db.execSQL("CREATE INDEX IF NOT EXISTS ${TABLE}_series ON $TABLE(device_id,metric,unit,day_start_ms,day_end_ms)")
            db.execSQL("CREATE INDEX IF NOT EXISTS ${TABLE}_source ON $TABLE(source_sha256)")
        }
    }

    /** Caller must have run [ensureSchema] in the containing transaction. */
    fun insert(db: SQLiteDatabase, entry: Entry) {
        db.execSQL("INSERT INTO $TABLE (generation_id,sample_id,device_id,metric,unit,day_start_ms,day_end_ms,source_sha256,payload) VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(entry.generation,entry.sample,entry.device,entry.metric,entry.unit,entry.start,entry.end,entry.source,entry.json().toString()))
    }

    fun clear(db: SQLiteDatabase) { ensureSchema(db); db.execSQL("DELETE FROM $TABLE") }

    fun entries(db: SQLiteDatabase): List<Entry> {
        ensureSchema(db)
        return db.rawQuery("SELECT payload FROM $TABLE ORDER BY generation_id,sample_id", null).use { c ->
            buildList { while (c.moveToNext()) add(parse(JSONObject(c.getString(0)))) }
        }
    }

    fun frozen(db: SQLiteDatabase, device: String, metric: String, unit: String, start: Long, end: Long): Boolean {
        return db.rawQuery("SELECT 1 FROM $TABLE WHERE device_id=? AND metric=? AND unit=? AND day_start_ms<? AND day_end_ms>? LIMIT 1",
            arrayOf(device,metric,unit,end.toString(),start.toString())).use { it.moveToFirst() }
    }

    fun covered(db: SQLiteDatabase, device: String, metric: String, unit: String, start: Long, end: Long, cancellation: android.os.CancellationSignal? = null): Boolean {
        cancellation?.throwIfCanceled()
        return db.rawQuery("SELECT 1 FROM $TABLE WHERE device_id=? AND metric=? AND unit=? AND day_start_ms<=? AND day_end_ms>=? LIMIT 1",
            arrayOf(device,metric,unit,start.toString(),end.toString()), cancellation).use { it.moveToFirst() }
    }

    /** Same source and exact decoded sample digest only; this also covers a newer decoder generation. */
    fun replayEntries(db: SQLiteDatabase, generation: String, source: String): Map<String,Entry> =
        db.rawQuery("SELECT payload FROM $TABLE WHERE generation_id=? OR source_sha256=?",arrayOf(generation,source)).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val e=parse(JSONObject(c.getString(0)))
                    check(e.generation == FitDecoderGeneration.id(e.source,e.decoder,e.profile)) { "Invalid FIT retention generation" }
                    check(e.generation == generation || e.source == source) { "FIT retention index conflicts with its payload" }
                    val previous=put(e.sample,e)
                    check(previous==null || previous.digest==e.digest) { "Compacted FIT identity conflicts across decoder generations" }
                }
            }
        }

    fun suppressReplay(entries: Map<String,Entry>, row: StoredFitGenerationObservation): Boolean {
        val entry = entries[row.sampleId] ?: return false
        check(entry.digest == FitDecoderGeneration.outputDigest(listOf(row))) { "Compacted FIT identity changed" }
        return true
    }

    /** Review-candidate IDs include their schema version; compare stable source coordinates and
     * the normalized decoded value so a candidate cannot reappear after that version changes. */
    fun reviewIdentities(entries: Collection<Entry>): Map<ReviewIdentity,List<Entry>> = entries.groupBy {
        ReviewIdentity(it.source, it.record, it.message, it.field)
    }

    fun suppressReviewCandidate(entriesByIdentity: Map<ReviewIdentity,List<Entry>>, device: String,
                                candidate: FitHistoricalObservations.ReviewCandidate): Boolean {
        val identity = ReviewIdentity(candidate.sourceFileSha256, candidate.recordOrdinal,
            candidate.globalMessageNumber, candidate.fieldNumber)
        val matches = entriesByIdentity[identity].orEmpty()
        if (matches.isEmpty()) return false
        val entry = matches.singleOrNull() ?: error("Multiple compacted FIT fields match one review candidate")
        val metricUnit = when (candidate.profileFieldName) {
            "stress_level_value" -> if (candidate.value in 1.0..100.0) "stress" to "device_scale" else null
            "reading_spo2" -> if (candidate.value in 1.0..100.0) "spo2" to "percent" else null
            "respiration_rate" -> if (candidate.value > 0.0) "respiration" to "breaths/min" else null
            "hrv_value" -> if (candidate.value > 0.0) "hrv" to "ms" else null
            "average_deviation" -> "skin_temperature_deviation" to "°C"
            "average_7_day_deviation" -> "skin_temperature_7_day_deviation" to "°C"
            "monitoring_cycles" -> "monitoring_cycles" to "cycles"
            else -> error("Compacted FIT review candidate metric changed across decoder versions")
        } ?: error("Compacted FIT review candidate value changed across decoder versions")
        val sourceUnit = when (candidate.profileFieldName) {
            "stress_level_value" -> "profile_raw"
            "reading_spo2" -> "percent"
            "respiration_rate" -> "breaths/min"
            "hrv_value" -> "ms"
            "average_deviation", "average_7_day_deviation" -> "°C"
            "monitoring_cycles" -> "cycles"
            else -> error("Compacted FIT review candidate unit is unsupported")
        }
        check(candidate.timestampEpochMillis != null) { "Compacted FIT review candidate lost its timestamp" }
        check(candidate.unit == sourceUnit) { "Compacted FIT review candidate unit changed across decoder versions" }
        val normalizedValue = if (candidate.profileFieldName == "monitoring_cycles") candidate.value / 2.0 else candidate.value
        val row = StoredFitGenerationObservation(entry.generation, entry.sample, device, metricUnit.first,
            candidate.timestampEpochMillis, normalizedValue, metricUnit.second, null, candidate.recordOrdinal,
            candidate.globalMessageNumber, candidate.fieldNumber, "PROFILE_VALID", candidate.timestampOrigin.name)
        check(entry.digest == FitDecoderGeneration.outputDigest(listOf(row))) {
            "Compacted FIT review candidate changed across decoder versions"
        }
        return true
    }

    fun hasEntries(db: SQLiteDatabase, cancellation: android.os.CancellationSignal? = null): Boolean {
        cancellation?.throwIfCanceled()
        return db.rawQuery("SELECT 1 FROM $TABLE LIMIT 1", null, cancellation).use { it.moveToFirst() }
    }

    /** Restore is still inside the containing replacement transaction. */
    fun verifyRestored(db: SQLiteDatabase) {
        val records=entries(db)
        if(records.isEmpty()) return
        for(e in records) {
            check(db.rawQuery("SELECT 1 FROM fit_sources WHERE source_sha256=?",arrayOf(e.source)).use { it.moveToFirst() }) { "Compacted FIT source missing" }
            check(e.generation==FitDecoderGeneration.id(e.source,e.decoder,e.profile)) { "Invalid compacted generation" }
            check(FitSelectiveRetention.isDailyHistorySource(db,e.source)) { "Compacted FIT source is not an eligible daily-history file" }
            check(!db.rawQuery("SELECT 1 FROM fit_generation_observations WHERE generation_id=? AND sample_id=?",arrayOf(e.generation,e.sample)).use { it.moveToFirst() }) { "Compacted raw row still present" }
        }
        for((_, group) in records.groupBy { listOf(it.device,it.metric,it.unit,it.start.toString(),it.end.toString()) }) {
            val e=group.first()
            check(group.map { it.sample }.toSet().size==group.size && group.all { it.coverage == e.coverage } &&
                group.size.toLong()==e.coverage.count && identityDigest(group)==e.coverage.identityDigest) {
                "Compacted FIT certificate inconsistent"
            }
            val bucket=db.rawQuery("SELECT value_count,value_sum,value_min,value_max,last_ms,last_value FROM ${ObservationRollups.TABLE} WHERE device_id=? AND metric=? AND unit=? AND tier_hours=24 AND bucket_start_ms=? AND bucket_end_ms=?",
                arrayOf(e.device,e.metric,e.unit,e.start.toString(),e.end.toString())).use { c ->
                if(c.moveToFirst()) Coverage(c.getLong(0),c.getDouble(1),c.getDouble(2),c.getDouble(3),c.getLong(4),c.getDouble(5),e.coverage.identityDigest) else null
            }
            check(bucket==e.coverage) { "Compacted FIT coverage missing or changed" }
        }
    }
}

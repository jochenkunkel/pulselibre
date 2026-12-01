package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** Durable, independent provenance for selectively compacted FIT rows. It deliberately
 * has no foreign key to the disposable raw observation or generation observation. */
internal object FitRetentionLedger {
    const val TABLE = "fit_retention_ledger"
    private val hash = Regex("[0-9a-f]{64}")

    data class Entry(val generation: String, val source: String, val sample: String,
        val device: String, val metric: String, val unit: String, val measured: Long,
        val start: Long, val end: Long, val digest: String, val record: Int, val message: Int,
        val field: Int, val decoder: String, val profile: String, val timestampOrigin: String,
        val quality: String, val qualityMetadata: String) {
        init {
            require(hash.matches(generation) && hash.matches(source) && hash.matches(digest))
            require(sample.isNotBlank() && sample.length <= 512 && device.isNotBlank() && metric.isNotBlank() && unit.isNotBlank())
            require(start >= 0 && end > start && measured in start until end && record >= 0 && field >= 0)
            require(message == 55 && quality == "PROFILE_VALID")
            require(timestampOrigin in setOf("DIRECT", "RECONSTRUCTED_TS16", "RECONSTRUCTED_COMPRESSED", "UNKNOWN"))
            require(decoder.isNotBlank() && profile.isNotBlank() && qualityMetadata.length <= 16384)
            JSONObject(qualityMetadata)
        }
        fun json() = JSONObject().put("k", "t").put("generation", generation).put("source", source)
            .put("sample", sample).put("device", device).put("metric", metric).put("unit", unit)
            .put("measured", measured).put("start", start).put("end", end).put("digest", digest)
            .put("record", record).put("message", message).put("field", field).put("decoder", decoder)
            .put("profile", profile).put("timestampOrigin", timestampOrigin).put("quality", quality)
            .put("qualityMetadata", JSONObject(qualityMetadata))
    }

    fun parse(o: JSONObject) = Entry(o.getString("generation"), o.getString("source"), o.getString("sample"),
        o.getString("device"), o.getString("metric"), o.getString("unit"), o.getLong("measured"),
        o.getLong("start"), o.getLong("end"), o.getString("digest"), o.getInt("record"), o.getInt("message"),
        o.getInt("field"), o.getString("decoder"), o.getString("profile"), o.getString("timestampOrigin"),
        o.getString("quality"), o.getJSONObject("qualityMetadata").toString())

    fun ensureSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE (
            generation_id TEXT NOT NULL, sample_id TEXT NOT NULL, device_id TEXT NOT NULL,
            metric TEXT NOT NULL, unit TEXT NOT NULL, day_start_ms INTEGER NOT NULL, day_end_ms INTEGER NOT NULL,
            payload TEXT NOT NULL, PRIMARY KEY(generation_id,sample_id))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS ${TABLE}_series ON $TABLE(device_id,metric,unit,day_start_ms,day_end_ms)")
    }

    fun insert(db: SQLiteDatabase, entry: Entry) {
        ensureSchema(db)
        db.execSQL("INSERT INTO $TABLE VALUES(?,?,?,?,?,?,?,?)", arrayOf<Any>(entry.generation,entry.sample,
            entry.device,entry.metric,entry.unit,entry.start,entry.end,entry.json().toString()))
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

    fun covered(db: SQLiteDatabase, device: String, metric: String, unit: String, start: Long, end: Long): Boolean {
        return db.rawQuery("SELECT 1 FROM $TABLE WHERE device_id=? AND metric=? AND unit=? AND day_start_ms<=? AND day_end_ms>=? LIMIT 1",
            arrayOf(device,metric,unit,start.toString(),end.toString())).use { it.moveToFirst() }
    }

    /** Same immutable generation and exact digest only. Changed content is an error, not a silent skip. */
    fun replayEntries(db: SQLiteDatabase, generation: String): Map<String,Entry> =
        db.rawQuery("SELECT payload FROM $TABLE WHERE generation_id=?",arrayOf(generation)).use { c ->
            buildMap { while (c.moveToNext()) { val e=parse(JSONObject(c.getString(0))); put(e.sample,e) } }
        }

    fun suppressReplay(entries: Map<String,Entry>, row: StoredFitGenerationObservation): Boolean {
        val entry = entries[row.sampleId] ?: return false
        check(entry.digest == FitDecoderGeneration.outputDigest(listOf(row))) { "Compacted FIT identity changed" }
        return true
    }

    fun hasEntries(db: SQLiteDatabase): Boolean = db.rawQuery("SELECT 1 FROM $TABLE LIMIT 1",null).use { it.moveToFirst() }

    /** Restore is still inside the containing replacement transaction. */
    fun verifyRestored(db: SQLiteDatabase) {
        val records=entries(db)
        if(records.isEmpty()) return
        for(e in records) {
            check(db.rawQuery("SELECT 1 FROM fit_sources WHERE source_sha256=?",arrayOf(e.source)).use { it.moveToFirst() }) { "Compacted FIT source missing" }
            check(e.generation==FitDecoderGeneration.id(e.source,e.decoder,e.profile)) { "Invalid compacted generation" }
            check(!db.rawQuery("SELECT 1 FROM fit_generation_observations WHERE generation_id=? AND sample_id=?",arrayOf(e.generation,e.sample)).use { it.moveToFirst() }) { "Compacted raw row still present" }
        }
        for((_, group) in records.groupBy { listOf(it.device,it.metric,it.unit,it.start.toString(),it.end.toString()) }) {
            val e=group.first()
            val count=db.rawQuery("SELECT value_count FROM ${ObservationRollups.TABLE} WHERE device_id=? AND metric=? AND unit=? AND tier_hours=24 AND bucket_start_ms=? AND bucket_end_ms=?",
                arrayOf(e.device,e.metric,e.unit,e.start.toString(),e.end.toString())).use { c -> if(c.moveToFirst()) c.getLong(0) else -1L }
            check(count==group.size.toLong()) { "Compacted FIT coverage missing" }
        }
    }
}

package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase

/**
 * #1016: the band's own sleep assessment, decoded from the raw fields the importer already keeps in
 * `fit_generation_fields` of the active decoder generations. Nothing is computed or estimated here.
 *
 * - 346 `sleep_assessment` (official FIT profile): sub-scores (uint8, 0xFF invalid), awakenings count,
 *   average stress during sleep (uint16 /100, 0xFFFF invalid).
 * - 521 (not in the public profile, checked once against the vendor app): field 3 sleep start, field 5 sleep end
 *   (uint32 FIT seconds), field 1 the score. Fields 8–10 are unknown and never read.
 * - 382 (not in the public profile, checked once): field 1 number of restless moments (uint8).
 *
 * Fail closed: a file needs exactly one 521 record with a plausible window and at most one 346 record, otherwise
 * it yields nothing. A field with an unexpected base type or size is treated as missing.
 */
object BandSleepAssessment {
    const val MSG_ASSESSMENT = 346
    const val MSG_WINDOW = 521
    const val MSG_RESTLESS = 382
    private const val FIT_EPOCH_S = 631_065_600L
    private const val MAX_WINDOW_MS = 20L * 3_600_000L

    data class Field(val record: Int, val message: Int, val field: Int, val baseType: Int, val bytes: ByteArray, val bigEndian: Boolean)

    data class Night(
        val startMs: Long,
        val endMs: Long,
        val score: Int?,
        val quality: Int?,
        val durationScore: Int?,
        val deepScore: Int?,
        val lightScore: Int?,
        val remScore: Int?,
        val awakeScore: Int?,
        val awakenings: Int?,
        val avgStress: Double?,
        val restlessMoments: Int?
    )

    /** Word band of a 0–100 score, as the vendor app uses it: 90+ excellent, 80+ good, 60+ fair, below poor. */
    enum class Band { EXCELLENT, GOOD, FAIR, POOR }

    fun band(score: Int): Band = when {
        score >= 90 -> Band.EXCELLENT
        score >= 80 -> Band.GOOD
        score >= 60 -> Band.FAIR
        else -> Band.POOR
    }

    private fun unsigned(f: Field, baseType: Int, size: Int): Long? {
        if (f.baseType != baseType || f.bytes.size != size) return null
        var v = 0L
        val order = if (f.bigEndian) f.bytes.indices else f.bytes.indices.reversed()
        for (i in order) v = (v shl 8) or (f.bytes[i].toLong() and 0xFF)
        val invalid = (1L shl (8 * size)) - 1
        return if (v == invalid) null else v
    }

    private fun u8(f: Field?) = f?.let { unsigned(it, 0x02, 1) }?.toInt()
    private fun score(f: Field?) = u8(f)?.takeIf { it in 0..100 }

    /** Decodes one FIT file's fields (all records of one generation). */
    fun decode(fields: List<Field>): Night? {
        val byRecord = fields.groupBy { it.message to it.record }
        val windows = byRecord.keys.filter { it.first == MSG_WINDOW }
        val assessments = byRecord.keys.filter { it.first == MSG_ASSESSMENT }
        val restless = byRecord.keys.filter { it.first == MSG_RESTLESS }
        if (windows.size != 1 || assessments.size > 1 || restless.size > 1) return null
        fun of(key: Pair<Int, Int>?, n: Int) = key?.let { k -> byRecord.getValue(k).singleOrNull { it.field == n } }
        val w = windows.single()
        val start = of(w, 3)?.let { unsigned(it, 0x86, 4) } ?: return null
        val end = of(w, 5)?.let { unsigned(it, 0x86, 4) } ?: return null
        val startMs = (start + FIT_EPOCH_S) * 1000L
        val endMs = (end + FIT_EPOCH_S) * 1000L
        if (endMs <= startMs || endMs - startMs > MAX_WINDOW_MS) return null
        val a = assessments.singleOrNull()
        val stress = of(a, 15)?.let { unsigned(it, 0x84, 2) }?.let { it / 100.0 }?.takeIf { it in 0.0..100.0 }
        return Night(
            startMs = startMs, endMs = endMs,
            score = score(of(a, 6)) ?: score(of(w, 1)),
            quality = score(of(a, 7)),
            durationScore = score(of(a, 4)),
            deepScore = score(of(a, 3)),
            lightScore = score(of(a, 5)),
            remScore = score(of(a, 9)),
            awakeScore = score(of(a, 0)),
            awakenings = u8(of(a, 11)),
            avgStress = stress,
            restlessMoments = u8(of(restless.singleOrNull(), 1))
        )
    }

    /** All decodable nights of the active generations, oldest first. */
    fun read(db: SQLiteDatabase): List<Night> {
        val byGeneration = HashMap<String, MutableList<Field>>()
        db.rawQuery("""SELECT f.generation_id, f.record_ordinal, f.global_message_number, f.field_number,
                COALESCE(f.base_type_code, -1), f.raw_bytes, f.big_endian
            FROM fit_generation_fields f JOIN fit_active_generations a ON a.generation_id = f.generation_id
            WHERE f.field_kind = 'STANDARD' AND f.global_message_number IN ($MSG_ASSESSMENT, $MSG_WINDOW, $MSG_RESTLESS)""", null).use { c ->
            while (c.moveToNext()) byGeneration.getOrPut(c.getString(0)) { ArrayList() }
                .add(Field(c.getInt(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getBlob(5), c.getInt(6) == 1))
        }
        return byGeneration.values.mapNotNull { decode(it) }.distinctBy { it.startMs to it.endMs }.sortedBy { it.startMs }
    }

    fun read(context: Context): List<Night> = try {
        CirqaDatabase(context).use { read(it.readableDatabase) }
    } catch (_: Exception) { emptyList() }

    /** The assessment whose window overlaps the given stage night most, or null. */
    fun forNight(all: List<Night>, firstMs: Long?, lastMs: Long?): Night? {
        if (firstMs == null || lastMs == null) return null
        return all.map { it to (minOf(it.endMs, lastMs) - maxOf(it.startMs, firstMs)) }
            .filter { it.second > 0 }.maxByOrNull { it.second }?.first
    }
}

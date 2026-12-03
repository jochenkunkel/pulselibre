package de.pulselibre

import android.content.Context
import androidx.annotation.WorkerThread

/**
 * Owner decision 29.11.2026: what PulseLibre keeps of the FIT files from the band, separately for
 *  - the decoded raw fields (all fields incl. unknown ones, the largest part of the database) and
 *  - the FIT originals (the files themselves, needed for a later re-decode with a better decoder).
 * Both default to "keep". "Discard" removes them automatically after each import (app maintenance); "delete all" does it
 * once now. The measurement values (pulse, SpO2, sleep …) are never touched.
 */
object FitStorageSettings {
    private const val KEY_STORE_FIELDS = "fit_parser_fields_store" // #812: new key, default off (the old key defaulted on)
    private const val KEY_KEEP_ORIGINALS = "fit_originals_keep"
    private fun prefs(context: Context) = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)

    /** #812: parser raw fields are stored only on request (default off); switching off stops new ones, deletes nothing. */
    fun keepFields(context: Context) = prefs(context).getBoolean(KEY_STORE_FIELDS, false)
    fun keepOriginals(context: Context) = prefs(context).getBoolean(KEY_KEEP_ORIGINALS, true)
    fun setKeepFields(context: Context, keep: Boolean) = prefs(context).edit().putBoolean(KEY_STORE_FIELDS, keep).apply()
    fun setKeepOriginals(context: Context, keep: Boolean) = prefs(context).edit().putBoolean(KEY_KEEP_ORIGINALS, keep).apply()

    fun fitRoot(context: Context) = java.io.File(context.applicationContext.filesDir, "verified_fit")

    data class Sizes(val fieldRows: Long, val fieldBytes: Long, val originalFiles: Int, val originalBytes: Long)

    @WorkerThread
    fun sizes(context: Context): Sizes = CirqaDatabase(context.applicationContext).use { db ->
        val (rows, bytes) = db.fitRawFieldSize()
        val (files, originalBytes) = db.fitOriginalSize(fitRoot(context))
        Sizes(rows, bytes, files, originalBytes)
    }

    /** Applies the "discard" choices; called from app maintenance after the FIT backfill. Returns true if something went. */
    @WorkerThread
    fun applyAutomatic(context: Context, db: CirqaDatabase): Boolean {
        var removed = false
        // #812: not storing raw fields never deletes existing ones silently – only "delete all" does
        if (!keepOriginals(context)) removed = db.discardFitOriginals(fitRoot(context)) > 0 || removed
        return removed
    }

    fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1048576.0)
        bytes >= 1024 -> "%.0f kB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}

/** #810 step 4 (owner 29.11.2026): retention of raw values and fine rollups, configurable; raw default = no limit. */
object RollupRetentionSettings {
    private const val KEY_RAW = "rollup_raw_days"
    private const val KEY_HOUR = "rollup_hour_days"
    private const val KEY_THREE = "rollup_3h_days"
    val RAW_CHOICES = listOf(0, 7, 14, 30, 90)
    val HOUR_CHOICES = listOf(30, 90, 180, 0)
    val THREE_CHOICES = listOf(365, 730, 0)
    private fun prefs(context: Context) = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)

    fun retention(context: Context): ObservationRollups.Retention {
        val settings = AggregationPreferences.read(context)
        fun days(tier: de.pulselibre.datenaggregation.Resolution): Int =
            settings.tiers.getValue(tier).keepFor?.toDays()?.toInt() ?: 0
        return ObservationRollups.Retention(settings.rawDays,
            days(de.pulselibre.datenaggregation.Resolution.HOUR),
            days(de.pulselibre.datenaggregation.Resolution.THREE_HOURS))
    }

    fun save(context: Context, r: ObservationRollups.Retention) =
        AggregationPreferences.saveLegacyRetention(context, r.rawDays, r.hourDays, r.threeHourDays)
}

/**
 * #810 (owner 30.11.2026): connection diagnostics in `events` (attempts, reconnects, sessions, sync steps) are kept for a
 * configurable time, default 7 days. Only these kinds are removed – readings, band activities and legacy records never.
 */
object DiagnosticEventRetention {
    private const val KEY_DAYS = "diagnostic_event_days"
    val CHOICES = listOf(7, 14, 30, 0)
    val KINDS = listOf("attempt_start", "attempt", "reconnect_scheduled", "session_start", "session_end", "sync_step")
    private fun prefs(context: Context) = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)
    fun days(context: Context) = prefs(context).getInt(KEY_DAYS, 7)
    fun save(context: Context, days: Int) = prefs(context).edit().putInt(KEY_DAYS, days).apply()

    /** Deletes diagnostic events received before now − [days] (0 = keep all). Returns the number of removed rows. */
    fun apply(db: android.database.sqlite.SQLiteDatabase, days: Int, nowMs: Long): Int {
        if (days <= 0) return 0
        // received_at_utc is stored as ISO-8601 UTC (Instant.toString form); a lexical compare is exact to the second
        val cutoff = java.time.Instant.ofEpochMilli(nowMs - days * 86_400_000L).toString()
        return db.delete("events", "kind IN (${KINDS.joinToString(",") { "?" }}) AND received_at_utc < ?", (KINDS + cutoff).toTypedArray())
    }
}

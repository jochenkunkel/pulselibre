package de.pulselibre

import android.content.Context
import androidx.annotation.WorkerThread

/**
 * Owner decision 29.11.2026: what PulsLibre keeps of the FIT files from the band, separately for
 *  - the decoded raw fields (all fields incl. unknown ones, the largest part of the database) and
 *  - the FIT originals (the files themselves, needed for a later re-decode with a better decoder).
 * Both default to "keep". "Discard" removes them automatically after each import (app maintenance); "delete all" does it
 * once now. The measurement values (pulse, SpO2, sleep …) are never touched.
 */
object FitStorageSettings {
    private const val KEY_KEEP_FIELDS = "fit_raw_fields_keep"
    private const val KEY_KEEP_ORIGINALS = "fit_originals_keep"
    private fun prefs(context: Context) = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE)

    fun keepFields(context: Context) = prefs(context).getBoolean(KEY_KEEP_FIELDS, true)
    fun keepOriginals(context: Context) = prefs(context).getBoolean(KEY_KEEP_ORIGINALS, true)
    fun setKeepFields(context: Context, keep: Boolean) = prefs(context).edit().putBoolean(KEY_KEEP_FIELDS, keep).apply()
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
        if (!keepFields(context)) removed = db.discardFitRawFields() > 0
        if (!keepOriginals(context)) removed = db.discardFitOriginals(fitRoot(context)) > 0 || removed
        return removed
    }

    fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1048576.0)
        bytes >= 1024 -> "%.0f kB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}

package de.pulselibre

import android.content.Context

/**
 * Non-sensitive diagnostics for the approved A2 migration of the known Welle-13C generic provenance table.
 * Stores only field normalization counters, row count, fixed status and exception type/stage; never values,
 * identifiers, timestamps of measurements or exception messages.
 */
internal object GenericProvenanceMigrationDiagnostics {
    private const val STORE = "generic_provenance_migration_diagnostics"
    private const val KEY_STATUS = "status"
    private const val KEY_MIGRATED_AT = "migrated_at_ms"
    private const val KEY_ROW_COUNT = "row_count"
    private const val KEY_FAILURE_STAGE = "failure_stage"
    private const val KEY_FAILURE_TYPE = "failure_type"
    private const val KEY_FAILED_AT = "failed_at_ms"
    private const val KEY_NORMALIZED_PREFIX = "normalized_"
    val NORMALIZED_FIELDS = listOf("vendor", "protocol", "decoder_version", "quality_code", "time_basis")

    data class Snapshot(
        val status: String,
        val migratedAtMs: Long,
        val rowCount: Int,
        val normalized: Map<String, Int>,
        val failureStage: String? = null,
        val failureType: String? = null,
        val failedAtMs: Long = 0L,
    ) {
        /** Fixed, human-readable summary with counters only; safe for diagnostics export/UI. */
        fun summary(): String {
            val counts = NORMALIZED_FIELDS.joinToString(", ") { "$it=${normalized[it] ?: 0}" }
            return when (status) {
                "migrated" -> "Provenienz-Migration: migriert ($rowCount Zeilen; normalisiert: $counts)"
                "failed" -> "Provenienz-Migration fehlgeschlagen: ${failureStage.orEmpty()} (${failureType.orEmpty()}); Original erhalten"
                else -> "Provenienz-Migration: $status"
            }
        }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    fun read(context: Context): Snapshot? {
        val p = prefs(context)
        val status = p.getString(KEY_STATUS, null) ?: return null
        return Snapshot(
            status = status,
            migratedAtMs = p.getLong(KEY_MIGRATED_AT, 0L),
            rowCount = p.getInt(KEY_ROW_COUNT, 0),
            normalized = NORMALIZED_FIELDS.associateWith { p.getInt(KEY_NORMALIZED_PREFIX + it, 0) },
            failureStage = p.getString(KEY_FAILURE_STAGE, null),
            failureType = p.getString(KEY_FAILURE_TYPE, null),
            failedAtMs = p.getLong(KEY_FAILED_AT, 0L),
        )
    }

    fun recordSuccess(context: Context, atMs: Long, rowCount: Int, normalized: Map<String, Int>) {
        try {
            val edit = prefs(context).edit()
                .putString(KEY_STATUS, "migrated")
                .putLong(KEY_MIGRATED_AT, atMs)
                .putInt(KEY_ROW_COUNT, rowCount)
                .remove(KEY_FAILURE_STAGE).remove(KEY_FAILURE_TYPE).remove(KEY_FAILED_AT)
            NORMALIZED_FIELDS.forEach { edit.putInt(KEY_NORMALIZED_PREFIX + it, normalized[it] ?: 0) }
            edit.commit()
        } catch (_: Exception) {
            // Diagnostics must never block or roll back an approved database migration.
        }
    }

    fun recordFailure(context: Context, stage: String, failureType: String, atMs: Long = System.currentTimeMillis()) {
        try {
            prefs(context).edit()
                .putString(KEY_STATUS, "failed")
                .putString(KEY_FAILURE_STAGE, stage)
                .putString(KEY_FAILURE_TYPE, failureType)
                .putLong(KEY_FAILED_AT, atMs)
                .commit()
        } catch (_: Exception) { }
    }

    fun summary(context: Context): String? = read(context)?.summary()
}

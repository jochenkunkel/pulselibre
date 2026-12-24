package de.pulselibre

import android.content.Context

/**
 * Non-sensitive diagnostics for the productive canonical wearable integration.
 * Only fixed outcome counters and timestamps are stored; never metric values, device IDs, sample IDs or exception text.
 */
internal object WearableCanonicalDiagnostics {
    private const val STORE = "wearable_canonical_diagnostics"
    private const val KEY_LAST_CODE = "last_code"
    private const val KEY_LAST_AT = "last_at_ms"
    private const val KEY_LAST_TYPE = "last_type"
    private const val KEY_PREFIX = "count_"

    private val COUNTERS = listOf(
        "live_inserted", "live_identical_duplicate", "live_identity_conflict", "live_invalid",
        "live_storage_failure", "live_persistence_uncertain", "live_exception",
        "history_committed", "history_identical_duplicate", "history_identity_conflict", "history_invalid",
        "history_storage_failure", "history_persistence_uncertain", "history_cancelled",
        "history_buffer_limit", "history_start_exception", "history_not_committed",
    )

    fun recordLiveOutcome(context: Context, outcome: CanonicalObservationWriteOutcome) {
        val code = when (outcome) {
            is CanonicalObservationWriteOutcome.Inserted -> "live_inserted"
            is CanonicalObservationWriteOutcome.IdenticalDuplicate -> "live_identical_duplicate"
            is CanonicalObservationWriteOutcome.IdentityConflict -> "live_identity_conflict"
            is CanonicalObservationWriteOutcome.Invalid -> "live_invalid"
            is CanonicalObservationWriteOutcome.StorageFailure -> "live_storage_failure"
            is CanonicalObservationWriteOutcome.PersistenceUncertain -> "live_persistence_uncertain"
            is CanonicalObservationWriteOutcome.RolledBack -> "live_storage_failure"
        }
        if (code == "live_inserted" || code == "live_identical_duplicate") {
            increment(context, code, code, null)
        } else {
            increment(context, code, code, outcome.javaClass.simpleName)
        }
    }

    fun recordLiveException(context: Context, failureType: String) {
        increment(context, "live_exception", "live_integration_exception", failureType)
    }

    fun recordHistoryReport(context: Context, report: CanonicalObservationWriteReport) {
        if (report.committed) {
            val code = if (report.persistedCount == 0 && report.identicalDuplicateCount > 0) {
                "history_identical_duplicate"
            } else "history_committed"
            increment(context, code, code, null)
            return
        }
        val code = when {
            report.persistenceUncertainCount > 0 -> "history_persistence_uncertain"
            report.conflictCount > 0 -> "history_identity_conflict"
            report.invalidCount > 0 -> "history_invalid"
            report.cancelled -> "history_cancelled"
            report.storageFailureCount > 0 || report.rolledBackCount > 0 -> "history_storage_failure"
            else -> "history_not_committed"
        }
        increment(context, code, code, null)
    }

    fun recordHistoryFailure(context: Context, code: String, failureType: String? = null) {
        if (code !in COUNTERS) return
        increment(context, code, code, failureType)
    }

    private fun increment(context: Context, counter: String, lastCode: String, failureType: String?) {
        try {
            val p = context.applicationContext.getSharedPreferences(STORE, Context.MODE_PRIVATE)
            val key = KEY_PREFIX + counter
            val previous = p.getInt(key, 0).toLong()
            val edit = p.edit()
                .putInt(key, (previous + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                .putString(KEY_LAST_CODE, lastCode)
                .putLong(KEY_LAST_AT, System.currentTimeMillis())
            if (failureType == null) edit.remove(KEY_LAST_TYPE) else edit.putString(KEY_LAST_TYPE, failureType.take(80))
            edit.commit()
        } catch (_: Exception) {
            // Diagnostics must never block or change the storage outcome.
        }
    }

    data class Snapshot(
        val counts: Map<String, Int>,
        val lastCode: String?,
        val lastAtMs: Long,
        val lastType: String?,
    )

    fun read(context: Context): Snapshot {
        val p = context.applicationContext.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        return Snapshot(
            counts = COUNTERS.associateWith { p.getInt(KEY_PREFIX + it, 0) },
            lastCode = p.getString(KEY_LAST_CODE, null),
            lastAtMs = p.getLong(KEY_LAST_AT, 0L),
            lastType = p.getString(KEY_LAST_TYPE, null),
        )
    }

    /** Fixed counters-only summary for the existing diagnostics panel/export. */
    fun summary(context: Context): String? {
        val snapshot = read(context)
        val parts = ArrayList<String>()
        val failures = listOf(
            "live_storage_failure" to "Live-Speicherfehler",
            "live_persistence_uncertain" to "Live-Persistenz unklar",
            "live_identity_conflict" to "Live-Konflikt",
            "live_invalid" to "Live-ungültig",
            "live_exception" to "Live-Ausnahme",
            "history_storage_failure" to "History-Speicherfehler",
            "history_persistence_uncertain" to "History-Persistenz unklar",
            "history_identity_conflict" to "History-Konflikt",
            "history_invalid" to "History-ungültig",
            "history_cancelled" to "History abgebrochen",
            "history_buffer_limit" to "History-Pufferlimit",
            "history_start_exception" to "History-Startausnahme",
            "history_not_committed" to "History nicht bestätigt",
        )
        failures.forEach { (key, label) ->
            val count = snapshot.counts[key] ?: 0
            if (count > 0) parts += "$label=$count"
        }
        val successes = listOf(
            "live_inserted" to "Live gespeichert",
            "live_identical_duplicate" to "Live identisches Duplikat",
            "history_committed" to "History gespeichert",
            "history_identical_duplicate" to "History identisches Duplikat",
        )
        successes.forEach { (key, label) ->
            val count = snapshot.counts[key] ?: 0
            if (count > 0) parts += "$label=$count"
        }
        if (parts.isEmpty()) return null
        return "Kanonische Integration: " + parts.joinToString(", ")
    }

    /** Removes all counters; test-only hygiene for isolated cases. */
    internal fun clear(context: Context) {
        try { context.applicationContext.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().clear().commit() } catch (_: Exception) {}
    }
}

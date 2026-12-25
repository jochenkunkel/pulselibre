package de.pulselibre

import android.content.Context
import java.util.WeakHashMap

/**
 * Non-sensitive diagnostics for the approved A2 migration of the known Welle-13C generic provenance table.
 * Stores only field normalization counters, row count, fixed status and exception type/stage; never values,
 * identifiers, timestamps of measurements or exception messages.
 *
 * Persistence is best effort and separate from the committed database transaction. A failed diagnostic commit/exception
 * is kept in memory as an explicit diagnostic-persistence uncertainty without turning a successfully committed
 * migration into a failed one; [retryPendingPersistence] persists the held snapshot later and is invoked at the
 * production worker-thread flush point [DiagnosticsCollector.collect]. Retries are explicit/flush-point controlled
 * (no unbounded background loop). If the process dies before a retry, that diagnostic-only persistence failure is not
 * durable (the migration transaction itself already committed); the successful retry records the diagnostic snapshot.
 */
internal object GenericProvenanceMigrationDiagnostics {
    private const val STORE = "generic_provenance_migration_diagnostics"
    private const val KEY_STATUS = "status"
    private const val KEY_MIGRATED_AT = "migrated_at_ms"
    private const val KEY_ROW_COUNT = "row_count"
    private const val KEY_FAILURE_STAGE = "failure_stage"
    private const val KEY_FAILURE_TYPE = "failure_type"
    private const val KEY_FAILED_AT = "failed_at_ms"
    private const val KEY_DIAG_FAILURE_TYPE = "diagnostic_persistence_failure_type"
    private const val KEY_NORMALIZED_PREFIX = "normalized_"
    val NORMALIZED_FIELDS = listOf("vendor", "protocol", "decoder_version", "quality_code", "time_basis")
    private val uncertainStates = WeakHashMap<Context, Snapshot>()

    data class Snapshot(
        val status: String,
        val migratedAtMs: Long,
        val rowCount: Int,
        val normalized: Map<String, Int>,
        val failureStage: String? = null,
        val failureType: String? = null,
        val failedAtMs: Long = 0L,
        val diagnosticPersistenceUncertain: Boolean = false,
        val diagnosticPersistenceFailureType: String? = null,
    ) {
        /** Fixed, human-readable summary with counters only; safe for diagnostics export/UI. */
        fun summary(): String {
            val counts = NORMALIZED_FIELDS.joinToString(", ") { "$it=${normalized[it] ?: 0}" }
            val base = when (status) {
                "migrated" -> "Provenienz-Migration: migriert ($rowCount Zeilen; normalisiert: $counts)"
                "failed" -> "Provenienz-Migration fehlgeschlagen: ${failureStage.orEmpty()} (${failureType.orEmpty()}); Original erhalten"
                else -> "Provenienz-Migration: $status"
            }
            return if (diagnosticPersistenceUncertain) {
                "$base; Diagnose-Persistenz unsicher (${diagnosticPersistenceFailureType ?: "unbekannt"})"
            } else base
        }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    private fun key(context: Context): Context = context.applicationContext ?: context

    private fun readStored(context: Context): Snapshot? {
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
            diagnosticPersistenceUncertain = false,
            diagnosticPersistenceFailureType = p.getString(KEY_DIAG_FAILURE_TYPE, null),
        )
    }

    fun read(context: Context): Snapshot? {
        val key = key(context)
        synchronized(uncertainStates) { uncertainStates[key]?.let { return it } }
        return readStored(context)
    }

    private fun persistSnapshot(context: Context, snapshot: Snapshot): Boolean {
        return try {
            val edit = prefs(context).edit().clear()
                .putString(KEY_STATUS, snapshot.status)
                .putLong(KEY_MIGRATED_AT, snapshot.migratedAtMs)
                .putInt(KEY_ROW_COUNT, snapshot.rowCount)
                .putLong(KEY_FAILED_AT, snapshot.failedAtMs)
            if (snapshot.failureStage == null) edit.remove(KEY_FAILURE_STAGE) else edit.putString(KEY_FAILURE_STAGE, snapshot.failureStage)
            if (snapshot.failureType == null) edit.remove(KEY_FAILURE_TYPE) else edit.putString(KEY_FAILURE_TYPE, snapshot.failureType)
            if (snapshot.diagnosticPersistenceFailureType == null) edit.remove(KEY_DIAG_FAILURE_TYPE)
            else edit.putString(KEY_DIAG_FAILURE_TYPE, snapshot.diagnosticPersistenceFailureType)
            NORMALIZED_FIELDS.forEach { edit.putInt(KEY_NORMALIZED_PREFIX + it, snapshot.normalized[it] ?: 0) }
            val committed = edit.commit()
            if (!committed) {
                recordUncertain(context, snapshot, "CommitReturnedFalse")
            }
            committed
        } catch (failure: Throwable) {
            recordUncertain(context, snapshot, failure.javaClass.simpleName.ifBlank { "Exception" })
            false
        }
    }

    private fun recordUncertain(context: Context, snapshot: Snapshot, failureType: String) {
        val key = key(context)
        val uncertain = snapshot.copy(
            diagnosticPersistenceUncertain = true,
            diagnosticPersistenceFailureType = failureType,
        )
        synchronized(uncertainStates) { uncertainStates[key] = uncertain }
    }

    private fun clearUncertain(context: Context) {
        val key = key(context)
        synchronized(uncertainStates) { uncertainStates.remove(key) }
    }

    /** Returns false only if the diagnostic row could not be persisted; the migrated DB transaction is unaffected. */
    fun recordSuccess(context: Context, atMs: Long, rowCount: Int, normalized: Map<String, Int>): Boolean {
        val snapshot = Snapshot(
            status = "migrated", migratedAtMs = atMs, rowCount = rowCount, normalized = normalized,
        )
        val persisted = persistSnapshot(context, snapshot)
        if (persisted) clearUncertain(context)
        return persisted
    }

    /** Returns false only if the diagnostic row could not be persisted; the migration failure itself is rethrown. */
    fun recordFailure(
        context: Context,
        stage: String,
        failureType: String,
        atMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val previous = try { read(context) } catch (_: Throwable) { null }
        val snapshot = Snapshot(
            status = "failed",
            migratedAtMs = previous?.migratedAtMs ?: 0L,
            rowCount = previous?.rowCount ?: 0,
            normalized = previous?.normalized ?: NORMALIZED_FIELDS.associateWith { 0 },
            failureStage = stage,
            failureType = failureType,
            failedAtMs = atMs,
        )
        val persisted = persistSnapshot(context, snapshot)
        if (persisted) clearUncertain(context)
        return persisted
    }

    /** Retries a held uncertain snapshot after a prior diagnostic commit/exception failure. */
    fun retryPendingPersistence(context: Context): Boolean {
        val key = key(context)
        val pending = synchronized(uncertainStates) { uncertainStates[key] } ?: return true
        // A successful retry persists the held status/counters without the transient uncertainty marker.
        val persisted = persistSnapshot(context, pending.copy(
            diagnosticPersistenceUncertain = false,
            diagnosticPersistenceFailureType = null,
        ))
        if (persisted) clearUncertain(context)
        return persisted
    }

    fun summary(context: Context): String? = read(context)?.summary()
}

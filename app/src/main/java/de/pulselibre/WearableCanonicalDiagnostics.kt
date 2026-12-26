package de.pulselibre

import android.content.Context
import android.content.SharedPreferences
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Non-sensitive, non-portable diagnostics for the canonical wearable integration.
 *
 * Counters and fixed reason codes are updated atomically in memory; no values, device/sample IDs, raw exception
 * messages or timestamps of measurements are stored. Persistence is coalesced asynchronously in bounded full-snapshot
 * writes (never one synchronous commit per live observation). A failed commit/exception is surfaced as
 * [Snapshot.persistenceUncertain] and counted; it is retried asynchronously / by an explicit [flush].
 *
 * Durability boundary: outcomes are in memory immediately. A background flush runs after a short debounce
 * ([FLUSH_DELAY_MS]) and [DiagnosticsCollector] flushes on its worker thread before export. Events recorded after the
 * last successful flush (including while a failed commit is being retried) are lost if the process is killed or
 * crashes. A failed persistence attempt cannot be reported by a snapshot reloaded from disk alone; the successful
 * snapshot after recovery records the accumulated failure counter. Automatic retries after a failed flush are bounded
 * ([MAX_AUTO_RETRIES]); an explicit [flush] or a later new event starts a fresh bounded retry chain. The explicit
 * worker-thread flush points are [DiagnosticsCollector.collect] and tests/exports.
 */
internal object WearableCanonicalDiagnostics {
    private const val STORE = "wearable_canonical_diagnostics"
    private const val KEY_SCHEMA = "diag_schema"
    private const val SCHEMA_VERSION = 2
    private const val KEY_LAST_ERROR_CODE = "last_error_code"
    private const val KEY_LAST_ERROR_TYPE = "last_error_type"
    private const val KEY_LAST_ERROR_AT = "last_error_at_ms"
    private const val KEY_LAST_SUCCESS_CODE = "last_success_code"
    private const val KEY_LAST_SUCCESS_AT = "last_success_at_ms"
    private const val KEY_PERSIST_FAILURES = "persist_failures"
    private const val KEY_LAST_PERSIST_FAILURE_TYPE = "last_persist_failure_type"
    private const val KEY_LAST_FLUSHED_AT = "last_flushed_at_ms"
    private const val KEY_PREFIX = "count_"
    private const val LEGACY_LAST_CODE = "last_code"
    private const val LEGACY_LAST_TYPE = "last_type"
    private const val LEGACY_LAST_AT = "last_at_ms"
    internal const val FLUSH_DELAY_MS = 150L
    private const val FAILED_RETRY_MS = 1_000L
    internal const val MAX_AUTO_RETRIES = 3

    private val COUNTERS = listOf(
        "live_inserted", "live_identical_duplicate", "live_identity_conflict", "live_invalid",
        "live_storage_failure", "live_persistence_uncertain", "live_exception",
        "history_committed", "history_identical_duplicate", "history_identity_conflict", "history_invalid",
        "history_storage_failure", "history_persistence_uncertain", "history_cancelled",
        "history_buffer_limit", "history_start_exception", "history_not_committed", "history_invalid_report",
        "history_adapter_failed", "history_session_ended",
        "history_pending_discarded_batches", "history_pending_discarded_records",
        "history_uncommitted_records",
        "skip_unknown_unit", "skip_incompatible_unit", "skip_non_finite", "skip_out_of_range",
        "skip_status_code", "skip_invalid_time", "skip_missing_time_basis", "skip_unsupported_value",
        "skip_unknown_metric", "skip_invalid_unit", "skip_invalid_device", "skip_invalid_metric",
        "skip_invalid_received_time", "skip_other",
        "quiescence_timeout", "quiescence_late_callback", "quiescence_duplicate_callback",
    )
    private val counterIndex = COUNTERS.withIndex().associate { it.value to it.index }
    private val successCodes = setOf("live_inserted", "live_identical_duplicate", "history_committed", "history_identical_duplicate")
    private val failureCodes = setOf(
        "live_invalid", "live_storage_failure", "live_persistence_uncertain", "live_identity_conflict", "live_exception",
        "history_invalid", "history_storage_failure", "history_persistence_uncertain", "history_identity_conflict",
        "history_cancelled", "history_buffer_limit", "history_start_exception", "history_not_committed",
        "history_invalid_report", "history_adapter_failed", "history_session_ended",
        "quiescence_timeout",
    )

    private class State(prefs: SharedPreferences) {
        val lock = Any()
        val persistLock = Any()
        val prefs: SharedPreferences = prefs
        val counts = IntArray(COUNTERS.size)
        var lastErrorCode: String? = null
        var lastErrorType: String? = null
        var lastErrorAtMs = 0L
        var lastSuccessCode: String? = null
        var lastSuccessAtMs = 0L
        var persistFailures = 0
        var lastPersistFailureType: String? = null
        var persistedAtMs = 0L
        var lastPersistAttemptAtMs = 0L
        var lastPersistSuccessAtMs = 0L
        var persistenceUncertain = false
        var dirty = false
        var closed = false
        var autoRetryAttempts = 0
        var scheduled: ScheduledFuture<*>? = null
    }

    private data class PersistSnapshot(
        val counts: IntArray,
        val lastErrorCode: String?,
        val lastErrorType: String?,
        val lastErrorAtMs: Long,
        val lastSuccessCode: String?,
        val lastSuccessAtMs: Long,
        val persistFailures: Int,
        val lastPersistFailureType: String?,
        val flushedAtMs: Long,
    )

    private val states = WeakHashMap<Context, State>()
    private val scheduler = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "wearable-canonical-diagnostics").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    private fun stateFor(context: Context): State {
        val key = context.applicationContext ?: context
        synchronized(states) {
            states[key]?.let { return it }
            val state = State(key.getSharedPreferences(STORE, Context.MODE_PRIVATE))
            loadLocked(state)
            states[key] = state
            return state
        }
    }

    private fun loadLocked(state: State) {
        val p = state.prefs
        COUNTERS.forEachIndexed { index, code -> state.counts[index] = p.getInt(KEY_PREFIX + code, 0) }
        val schema = p.getInt(KEY_SCHEMA, 0)
        if (schema >= SCHEMA_VERSION) {
            state.lastErrorCode = p.getString(KEY_LAST_ERROR_CODE, null)
            state.lastErrorType = p.getString(KEY_LAST_ERROR_TYPE, null)
            state.lastErrorAtMs = p.getLong(KEY_LAST_ERROR_AT, 0L)
            state.lastSuccessCode = p.getString(KEY_LAST_SUCCESS_CODE, null)
            state.lastSuccessAtMs = p.getLong(KEY_LAST_SUCCESS_AT, 0L)
            state.persistFailures = p.getInt(KEY_PERSIST_FAILURES, 0)
            state.lastPersistFailureType = p.getString(KEY_LAST_PERSIST_FAILURE_TYPE, null)
            state.persistedAtMs = p.getLong(KEY_LAST_FLUSHED_AT, 0L)
        } else {
            // Version 1 stored a single lastCode that success used to overwrite. Recover error/success best-effort.
            val legacyCode = p.getString(LEGACY_LAST_CODE, null)
            val legacyType = p.getString(LEGACY_LAST_TYPE, null)
            val legacyAt = p.getLong(LEGACY_LAST_AT, 0L)
            if (legacyCode != null) {
                if (legacyCode in failureCodes) {
                    state.lastErrorCode = legacyCode
                    state.lastErrorType = legacyType
                    state.lastErrorAtMs = legacyAt
                } else {
                    state.lastSuccessCode = legacyCode
                    state.lastSuccessAtMs = legacyAt
                }
            }
        }
    }

    private fun scheduleFlushLocked(state: State, delayMs: Long = FLUSH_DELAY_MS) {
        if (state.closed) return
        state.dirty = true
        if (state.scheduled != null) return
        state.autoRetryAttempts = 0
        try {
            state.scheduled = scheduler.schedule({ runScheduledFlush(state) }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            state.scheduled = null
        }
    }

    /** Bounded automatic retry chain for a failed persistence attempt; explicit flush/new events can reset it. */
    private fun scheduleRetryLocked(state: State) {
        if (state.closed || state.scheduled != null) return
        if (state.autoRetryAttempts >= MAX_AUTO_RETRIES) return
        state.autoRetryAttempts++
        val delayMs = FAILED_RETRY_MS * state.autoRetryAttempts
        try {
            state.scheduled = scheduler.schedule({ runScheduledFlush(state) }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            state.scheduled = null
        }
    }

    private fun runScheduledFlush(state: State) {
        synchronized(state.lock) {
            state.scheduled = null
            if (state.closed || !state.dirty) return
        }
        performFlush(state)
    }

    /** Persists one complete snapshot; a failed commit/exception is recorded and retried without touching outcomes. */
    private fun performFlush(state: State): Boolean {
        synchronized(state.persistLock) {
            val snapshot: PersistSnapshot
            synchronized(state.lock) {
                if (state.closed) return false
                if (!state.dirty && !state.persistenceUncertain) return true
                state.dirty = false
                snapshot = PersistSnapshot(
                    counts = state.counts.copyOf(),
                    lastErrorCode = state.lastErrorCode,
                    lastErrorType = state.lastErrorType,
                    lastErrorAtMs = state.lastErrorAtMs,
                    lastSuccessCode = state.lastSuccessCode,
                    lastSuccessAtMs = state.lastSuccessAtMs,
                    persistFailures = state.persistFailures,
                    lastPersistFailureType = state.lastPersistFailureType,
                    flushedAtMs = System.currentTimeMillis(),
                )
            }
            var failureType: String? = null
            var committed = false
            try {
                val edit = state.prefs.edit()
                edit.clear()
                edit.putInt(KEY_SCHEMA, SCHEMA_VERSION)
                COUNTERS.forEachIndexed { index, code ->
                    val value = snapshot.counts[index]
                    if (value != 0) edit.putInt(KEY_PREFIX + code, value)
                }
                snapshot.lastErrorCode?.let { edit.putString(KEY_LAST_ERROR_CODE, it) }
                snapshot.lastErrorType?.let { edit.putString(KEY_LAST_ERROR_TYPE, it) }
                if (snapshot.lastErrorAtMs != 0L) edit.putLong(KEY_LAST_ERROR_AT, snapshot.lastErrorAtMs)
                snapshot.lastSuccessCode?.let { edit.putString(KEY_LAST_SUCCESS_CODE, it) }
                if (snapshot.lastSuccessAtMs != 0L) edit.putLong(KEY_LAST_SUCCESS_AT, snapshot.lastSuccessAtMs)
                if (snapshot.persistFailures != 0) edit.putInt(KEY_PERSIST_FAILURES, snapshot.persistFailures)
                snapshot.lastPersistFailureType?.let { edit.putString(KEY_LAST_PERSIST_FAILURE_TYPE, it) }
                edit.putLong(KEY_LAST_FLUSHED_AT, snapshot.flushedAtMs)
                committed = edit.commit()
                if (!committed) failureType = "CommitReturnedFalse"
            } catch (failure: Throwable) {
                failureType = safeType(failure)
            }
            val now = System.currentTimeMillis()
            synchronized(state.lock) {
                state.lastPersistAttemptAtMs = now
                if (committed) {
                    state.persistedAtMs = snapshot.flushedAtMs
                    state.lastPersistSuccessAtMs = now
                    state.persistenceUncertain = false
                    state.autoRetryAttempts = 0
                    if (state.dirty && !state.closed) {
                        scheduleFlushLocked(state)
                    }
                } else {
                    state.dirty = true
                    state.persistenceUncertain = true
                    state.persistFailures = saturatingInc(state.persistFailures)
                    state.lastPersistFailureType = failureType ?: "CommitReturnedFalse"
                    if (!state.closed) scheduleRetryLocked(state)
                }
            }
            return committed
        }
    }

    private fun saturatingInc(value: Int): Int = if (value == Int.MAX_VALUE) Int.MAX_VALUE else value + 1

    private fun saturatingAdd(value: Int, amount: Int): Int {
        if (amount <= 0) return value
        val sum = value.toLong() + amount.toLong()
        return if (sum >= Int.MAX_VALUE.toLong()) Int.MAX_VALUE else sum.toInt()
    }

    private fun safeType(failure: Throwable): String = failure.javaClass.simpleName.take(80).ifBlank { "Exception" }

    private val exactReasonCodes = mapOf(
        "UNKNOWN_METRIC" to "UNKNOWN_METRIC",
        "UNKNOWN_UNIT" to "UNKNOWN_UNIT",
        "INCOMPATIBLE_UNIT" to "INCOMPATIBLE_UNIT",
        "NON_FINITE" to "NON_FINITE",
        "OUT_OF_RANGE" to "OUT_OF_RANGE",
        "STATUS_CODE" to "STATUS_CODE",
        "INVALID_TIME" to "INVALID_TIME",
        "MISSING_TIME_BASIS" to "MISSING_TIME_BASIS",
        "UNSUPPORTED_VALUE" to "UNSUPPORTED_VALUE",
        "INVALID_UNIT" to "INVALID_UNIT",
        "INVALID_DEVICE" to "INVALID_DEVICE",
        "INVALID_METRIC" to "INVALID_METRIC",
        "INVALID_RECEIVED_TIME" to "INVALID_RECEIVED_TIME",
        // Exact legacy WriteContract.invalidReason texts (normalized uppercase underscores) — no substring matching.
        "BLANK_DEVICEID" to "INVALID_DEVICE",
        "BLANK_METRIC" to "INVALID_METRIC",
        "BLANK_UNIT" to "INVALID_UNIT",
        "NEGATIVE_MEASURED_TIME" to "INVALID_TIME",
        "NON_FINITE_VALUE" to "NON_FINITE",
        "NEGATIVE_RECEIVED_TIME" to "INVALID_RECEIVED_TIME",
    )

    /** Exact token/legacy-text classification; unknown or overlapping free text falls back rather than guessing. */
    private fun invalidReasonCode(reason: String?, fallback: String = "OTHER"): String {
        val normalized = reason
            ?.trim()
            ?.uppercase(Locale.ROOT)
            ?.replace('-', '_')
            ?.replace(' ', '_')
            .orEmpty()
        return exactReasonCodes[normalized] ?: fallback
    }

    private fun skipCounterCode(reasonCode: String): String = when (reasonCode) {
        "UNKNOWN_UNIT" -> "skip_unknown_unit"
        "INCOMPATIBLE_UNIT" -> "skip_incompatible_unit"
        "NON_FINITE" -> "skip_non_finite"
        "OUT_OF_RANGE" -> "skip_out_of_range"
        "STATUS_CODE" -> "skip_status_code"
        "INVALID_TIME" -> "skip_invalid_time"
        "MISSING_TIME_BASIS" -> "skip_missing_time_basis"
        "UNSUPPORTED_VALUE" -> "skip_unsupported_value"
        "UNKNOWN_METRIC" -> "skip_unknown_metric"
        "INVALID_UNIT" -> "skip_invalid_unit"
        "INVALID_DEVICE" -> "skip_invalid_device"
        "INVALID_METRIC" -> "skip_invalid_metric"
        "INVALID_RECEIVED_TIME" -> "skip_invalid_received_time"
        else -> "skip_other"
    }

    private fun recordEvent(
        context: Context,
        code: String,
        failureType: String?,
        isFailure: Boolean,
        reasonCode: String? = null,
        extraCounter: String? = null,
        extraAmount: Int = 1,
    ) {
        try {
            val state = stateFor(context)
            val now = System.currentTimeMillis()
            synchronized(state.lock) {
                state.counts[counterIndex.getValue(code)] = saturatingInc(state.counts[counterIndex.getValue(code)])
                if (reasonCode != null) {
                    val reasonCounter = skipCounterCode(reasonCode)
                    state.counts[counterIndex.getValue(reasonCounter)] =
                        saturatingInc(state.counts[counterIndex.getValue(reasonCounter)])
                }
                if (extraCounter != null) {
                    val index = counterIndex.getValue(extraCounter)
                    state.counts[index] = saturatingAdd(state.counts[index], extraAmount)
                }
                if (isFailure) {
                    state.lastErrorCode = code
                    state.lastErrorType = failureType?.take(80)
                    state.lastErrorAtMs = now
                } else {
                    state.lastSuccessCode = code
                    state.lastSuccessAtMs = now
                }
                scheduleFlushLocked(state)
            }
        } catch (_: Throwable) {
            // Diagnosis is best effort and must never alter the storage path.
        }
    }

    fun recordLiveOutcome(context: Context, outcome: CanonicalObservationWriteOutcome) {
        when (outcome) {
            is CanonicalObservationWriteOutcome.Inserted ->
                recordEvent(context, "live_inserted", null, isFailure = false)
            is CanonicalObservationWriteOutcome.IdenticalDuplicate ->
                recordEvent(context, "live_identical_duplicate", null, isFailure = false)
            is CanonicalObservationWriteOutcome.IdentityConflict ->
                recordEvent(context, "live_identity_conflict", outcome.javaClass.simpleName, isFailure = true,
                    reasonCode = null)
            is CanonicalObservationWriteOutcome.Invalid ->
                recordEvent(context, "live_invalid", outcome.javaClass.simpleName, isFailure = true,
                    reasonCode = invalidReasonCode(outcome.reason))
            is CanonicalObservationWriteOutcome.StorageFailure ->
                recordEvent(context, "live_storage_failure", outcome.javaClass.simpleName, isFailure = true)
            is CanonicalObservationWriteOutcome.PersistenceUncertain ->
                recordEvent(context, "live_persistence_uncertain", outcome.javaClass.simpleName, isFailure = true)
            is CanonicalObservationWriteOutcome.RolledBack ->
                recordEvent(context, "live_storage_failure", outcome.javaClass.simpleName, isFailure = true)
        }
    }

    /** A rejected generic observation that never reached storage (expected CIRQA markers must call nothing here). */
    fun recordLiveSkipped(context: Context, reason: String) {
        val code = invalidReasonCode(reason)
        recordEvent(context, "live_invalid", code, isFailure = true, reasonCode = code)
    }

    fun recordLiveException(context: Context, failureType: String) {
        recordEvent(context, "live_exception", failureType, isFailure = true)
    }

    fun recordHistorySkipped(context: Context, reason: String) {
        val code = invalidReasonCode(reason)
        recordEvent(context, "history_invalid", code, isFailure = true, reasonCode = code)
    }

    fun recordHistoryReport(context: Context, report: CanonicalObservationWriteReport) {
        if (!report.hasConsistentResultPartition) {
            // Fail-closed contract/technical error: never a success and never a guessed record count.
            recordEvent(context, "history_invalid_report", "InvalidReportPartition", isFailure = true)
            return
        }
        if (report.committed) {
            val code = if (report.persistedCount == 0 && report.identicalDuplicateCount > 0) {
                "history_identical_duplicate"
            } else "history_committed"
            recordEvent(context, code, null, isFailure = false)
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
        // Explicit input-record contract: technical transaction/helper failures in `outcomes` are not records.
        // The diagnostic counter deliberately groups confirmed non-persisted and persistence-uncertain records; it
        // never claims that uncertain records were confirmed lost, and identical duplicates are not included.
        val uncommitted = report.uncommittedRecordCount
        recordEvent(context, code, null, isFailure = true,
            extraCounter = "history_uncommitted_records", extraAmount = uncommitted)
    }

    fun recordHistoryFailure(context: Context, code: String, failureType: String? = null) {
        if (code !in counterIndex || code in successCodes) return
        recordEvent(context, code, failureType, isFailure = true)
    }

    /** Counts pending history records discarded by cancel/overflow/failure/session end without extra text. */
    fun recordHistoryPendingDiscarded(context: Context, records: Int) {
        if (records <= 0) return
        try {
            val state = stateFor(context)
            val now = System.currentTimeMillis()
            synchronized(state.lock) {
                val batches = counterIndex.getValue("history_pending_discarded_batches")
                val rows = counterIndex.getValue("history_pending_discarded_records")
                state.counts[batches] = saturatingInc(state.counts[batches])
                state.counts[rows] = saturatingAdd(state.counts[rows], records)
                state.lastErrorCode = state.lastErrorCode ?: "history_pending_discarded_records"
                state.lastErrorType = state.lastErrorType ?: "PendingDiscarded"
                state.lastErrorAtMs = now
                scheduleFlushLocked(state)
            }
        } catch (_: Throwable) {}
    }

    /** Fixed technical counter only (no measurement/device/personal data, no lastCode overwrite). */
    private fun recordTechnicalCounter(context: Context, code: String) {
        try {
            val state = stateFor(context)
            synchronized(state.lock) {
                val index = counterIndex.getValue(code)
                state.counts[index] = saturatingInc(state.counts[index])
                scheduleFlushLocked(state)
            }
        } catch (_: Throwable) {}
    }

    /** A bounded quiescence timeout is a visible failure diagnostic; it never confirms quiescence or releases resources. */
    fun recordQuiescenceTimeout(context: Context) {
        recordEvent(context, "quiescence_timeout", "QuiescenceTimeout", isFailure = true)
    }

    fun recordQuiescenceLateCallback(context: Context) {
        recordTechnicalCounter(context, "quiescence_late_callback")
    }

    fun recordQuiescenceDuplicateCallback(context: Context) {
        recordTechnicalCounter(context, "quiescence_duplicate_callback")
    }

    data class Snapshot(
        val counts: Map<String, Int>,
        val lastCode: String?,
        val lastAtMs: Long,
        val lastType: String?,
        val lastErrorCode: String? = null,
        val lastErrorType: String? = null,
        val lastErrorAtMs: Long = 0L,
        val lastSuccessCode: String? = null,
        val lastSuccessAtMs: Long = 0L,
        val persistenceUncertain: Boolean = false,
        val diagnosticsPersistFailures: Int = 0,
        val lastDiagnosticsPersistFailureType: String? = null,
        val lastFlushedAtMs: Long = 0L,
        val pendingFlush: Boolean = false,
    )

    fun read(context: Context): Snapshot {
        val state = stateFor(context)
        synchronized(state.lock) {
            val snapshot = Snapshot(
                counts = COUNTERS.withIndex().associate { it.value to state.counts[it.index] },
                lastCode = state.lastErrorCode ?: state.lastSuccessCode,
                lastAtMs = maxOf(state.lastErrorAtMs, state.lastSuccessAtMs),
                lastType = state.lastErrorType,
                lastErrorCode = state.lastErrorCode,
                lastErrorType = state.lastErrorType,
                lastErrorAtMs = state.lastErrorAtMs,
                lastSuccessCode = state.lastSuccessCode,
                lastSuccessAtMs = state.lastSuccessAtMs,
                persistenceUncertain = state.persistenceUncertain,
                diagnosticsPersistFailures = state.persistFailures,
                lastDiagnosticsPersistFailureType = state.lastPersistFailureType,
                lastFlushedAtMs = state.persistedAtMs,
                pendingFlush = state.dirty,
            )
            return snapshot
        }
    }

    /** Explicit flush point for worker-thread diagnostics export and tests. Returns false on persistence failure. */
    internal fun flush(context: Context): Boolean {
        val state = stateFor(context)
        return performFlush(state)
    }

    private val failureLabels = listOf(
        "live_invalid" to "Live-ungültig",
        "live_storage_failure" to "Live-Speicherfehler",
        "live_persistence_uncertain" to "Live-Persistenz unklar",
        "live_identity_conflict" to "Live-Konflikt",
        "live_exception" to "Live-Ausnahme",
        "history_invalid" to "History-ungültig",
        "history_storage_failure" to "History-Speicherfehler",
        "history_persistence_uncertain" to "History-Persistenz unklar",
        "history_identity_conflict" to "History-Konflikt",
        "history_cancelled" to "History abgebrochen",
        "history_buffer_limit" to "History-Pufferlimit",
        "history_start_exception" to "History-Startausnahme",
        "history_adapter_failed" to "History-Adapterfehler",
        "history_session_ended" to "History-Sitzungsende",
        "history_not_committed" to "History nicht bestätigt",
        "history_invalid_report" to "History ungültiger Report",
        "history_pending_discarded_batches" to "History-Pending-Batches verworfen",
        "history_pending_discarded_records" to "History-Pending-Datensätze verworfen",
        "history_uncommitted_records" to "History-nicht-bestätigte Datensätze",
        "quiescence_timeout" to "Quiescence-Timeout",
        "quiescence_late_callback" to "Quiescence verspäteter Callback",
        "quiescence_duplicate_callback" to "Quiescence doppelter Callback",
    )
    private val successLabels = listOf(
        "live_inserted" to "Live gespeichert",
        "live_identical_duplicate" to "Live identisches Duplikat",
        "history_committed" to "History gespeichert",
        "history_identical_duplicate" to "History identisches Duplikat",
    )
    private val reasonLabels = listOf(
        "skip_unknown_unit" to "UNKNOWN_UNIT",
        "skip_incompatible_unit" to "INCOMPATIBLE_UNIT",
        "skip_non_finite" to "NON_FINITE",
        "skip_out_of_range" to "OUT_OF_RANGE",
        "skip_status_code" to "STATUS_CODE",
        "skip_invalid_time" to "INVALID_TIME",
        "skip_missing_time_basis" to "MISSING_TIME_BASIS",
        "skip_unsupported_value" to "UNSUPPORTED_VALUE",
        "skip_unknown_metric" to "UNKNOWN_METRIC",
        "skip_invalid_unit" to "INVALID_UNIT",
        "skip_invalid_device" to "INVALID_DEVICE",
        "skip_invalid_metric" to "INVALID_METRIC",
        "skip_invalid_received_time" to "INVALID_RECEIVED_TIME",
        "skip_other" to "OTHER",
    )

    /** Fixed counters-only summary for the existing diagnostics panel/export. */
    fun summary(context: Context): String? {
        val snapshot = read(context)
        val parts = ArrayList<String>()
        failureLabels.forEach { (key, label) ->
            val count = snapshot.counts[key] ?: 0
            if (count > 0) parts += "$label=$count"
        }
        successLabels.forEach { (key, label) ->
            val count = snapshot.counts[key] ?: 0
            if (count > 0) parts += "$label=$count"
        }
        val reasons = reasonLabels.mapNotNull { (key, label) ->
            val count = snapshot.counts[key] ?: 0
            if (count > 0) "$label=$count" else null
        }
        if (reasons.isNotEmpty()) parts += "Ablehnungsgründe: " + reasons.joinToString(", ")
        snapshot.lastErrorCode?.let { code ->
            val suffix = snapshot.lastErrorType?.let { " ($it)" } ?: ""
            parts += "Letzter Fehler: $code$suffix"
        }
        snapshot.lastSuccessCode?.let { parts += "Letzter Erfolg: $it" }
        if (snapshot.persistenceUncertain) {
            val suffix = snapshot.lastDiagnosticsPersistFailureType?.let { " ($it)" } ?: ""
            parts += "Diagnose-Persistenz unsicher: Fehler=${snapshot.diagnosticsPersistFailures}$suffix"
        } else if (snapshot.diagnosticsPersistFailures > 0) {
            parts += "Diagnose-Persistenzfehler bisher=${snapshot.diagnosticsPersistFailures}"
        }
        if (parts.isEmpty()) return null
        return "Kanonische Integration: " + parts.joinToString(", ")
    }

    /** Removes all counters and state; test-only hygiene for isolated cases. */
    internal fun clear(context: Context) {
        val key = context.applicationContext ?: context
        val removed = synchronized(states) { states.remove(key) }
        if (removed != null) {
            synchronized(removed.lock) {
                removed.closed = true
                removed.scheduled?.cancel(false)
                removed.scheduled = null
            }
        }
        try { key.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().clear().commit() } catch (_: Exception) {}
    }
}

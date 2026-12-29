package de.pulselibre

import android.content.Context

/** Local, non-sensitive record of the last scheduled aggregation/retention pass. */
internal object AggregationMaintenanceDiagnostics {
    private const val STORE = "aggregation_maintenance_diagnostics"
    private const val STATUS = "status"
    private const val STARTED = "started_ms"
    private const val FINISHED = "finished_ms"
    private const val LAST_SUCCESS = "last_success_ms"
    private const val FAILURES = "failure_count"
    private const val LAST_FAILURE = "last_failure"
    private const val FIT_DELETED = "fit_raw_deleted"
    private const val EXAMINED = "fit_days_examined"
    private const val SKIPPED = "fit_days_skipped"
    private const val BLOCKERS = "fit_blockers"
    private const val LIVE_DELETED = "live_raw_deleted"
    private const val LIVE_PROTECTED = "live_protected_windows"
    private const val LIVE_BLOCKER = "live_blocker"
    private const val BACKFILL_PENDING = "backfill_pending"

    data class Snapshot(
        val status: String,
        val startedAtMs: Long,
        val finishedAtMs: Long,
        val lastSuccessfulAtMs: Long,
        val failures: Int,
        val lastFailure: String,
        val fitDeleted: Int,
        val examinedDays: Int,
        val skippedDays: Int,
        val blockers: String,
        val liveDeleted: Int,
        val liveProtectedWindows: Int,
        val liveBlocker: String,
        val backfillPending: Boolean = false
    )

    private fun store(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    fun start(context: Context, nowMs: Long = System.currentTimeMillis()) {
        store(context).edit().putString(STATUS, "running").putLong(STARTED, nowMs)
            .putLong(FINISHED, 0).putInt(FAILURES, 0).putString(LAST_FAILURE, "")
            .putInt(FIT_DELETED, 0).putInt(EXAMINED, 0).putInt(SKIPPED, 0)
            .putString(BLOCKERS, "").putInt(LIVE_DELETED, 0).putInt(LIVE_PROTECTED, 0)
            .putString(LIVE_BLOCKER, "").putBoolean(BACKFILL_PENDING, false).apply()
    }

    fun recordSelectiveRetention(context: Context, report: AggregationMaintenance.SelectiveRetentionReport) {
        store(context).edit().putInt(FIT_DELETED, report.deleted).putInt(EXAMINED, report.examinedDays)
            .putInt(SKIPPED, report.skippedDays)
            .putString(BLOCKERS, report.blockers.entries.joinToString(", ") { "${it.key}:${it.value}" })
            .apply()
    }

    fun recordLiveRetention(context: Context, report: LiveRollups.LiveRetentionReport) {
        store(context).edit().putInt(LIVE_DELETED, report.deletedEvents)
            .putInt(LIVE_PROTECTED, report.protectedWindows)
            .putString(LIVE_BLOCKER, report.blocker.orEmpty()).apply()
    }

    fun recordBackfillPending(context: Context, pending: Boolean) {
        store(context).edit().putBoolean(BACKFILL_PENDING, pending).apply()
    }

    /** Store only the stage and exception type; exception messages may contain user data. */
    fun recordFailure(context: Context, stage: String, error: Exception) {
        val p = store(context)
        p.edit().putInt(FAILURES, p.getInt(FAILURES, 0) + 1)
            .putString(LAST_FAILURE, "$stage (${error.javaClass.simpleName}${failureSite(error)})").apply()
    }

    /**
     * #875 (S10 10.12.2026): "FIT-import (SQLiteDatabaseLockedException)" did not say which step or lock it was, and
     * the emulator did not reproduce it. Adds only the SQLite result code (e.g. "code 5 SQLITE_BUSY") and the first
     * app stack frame (class.method:line) – never the message text, SQL arguments or data.
     */
    /** #875: "stage [refresh Ns]" when a measurement refresh ran at failure time; pure so it can be tested. */
    internal fun withConcurrentRefresh(stage: String, refreshRunningMs: Long?): String =
        if (refreshRunningMs == null) stage else "$stage [refresh ${refreshRunningMs / 1000}s]"

    internal fun failureSite(error: Throwable): String {
        val code = Regex("""code \d+(?: [A-Z_]+)?""").find(error.message.orEmpty())?.value
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("de.pulselibre.") }
            ?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        return listOfNotNull(code, frame).joinToString(prefix = if (code != null || frame != null) "; " else "", separator = "; ")
    }

    fun finish(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val p = store(context)
        val partial = p.getBoolean(BACKFILL_PENDING, false) || p.getInt(FAILURES, 0) > 0 || p.getInt(SKIPPED, 0) > 0 ||
            p.getString(LIVE_BLOCKER, "").orEmpty().isNotBlank()
        val editor = p.edit().putString(STATUS, if (partial) "partial" else "complete").putLong(FINISHED, nowMs)
        if (p.getInt(FAILURES, 0) == 0) editor.putLong(LAST_SUCCESS, nowMs)
        editor.apply()
    }

    fun read(context: Context, nowMs: Long = System.currentTimeMillis()): Snapshot {
        val p = store(context)
        val started = p.getLong(STARTED, 0)
        val storedStatus = p.getString(STATUS, "never") ?: "never"
        val status = if (storedStatus == "running" && started > 0 &&
            nowMs - started > 24 * 60 * 60 * 1000L) "interrupted" else storedStatus
        return Snapshot(status, started, p.getLong(FINISHED, 0), p.getLong(LAST_SUCCESS, 0),
            p.getInt(FAILURES, 0), p.getString(LAST_FAILURE, "") ?: "",
            p.getInt(FIT_DELETED, 0), p.getInt(EXAMINED, 0), p.getInt(SKIPPED, 0),
            p.getString(BLOCKERS, "") ?: "", p.getInt(LIVE_DELETED, 0), p.getInt(LIVE_PROTECTED, 0),
            p.getString(LIVE_BLOCKER, "") ?: "", p.getBoolean(BACKFILL_PENDING, false))
    }
}

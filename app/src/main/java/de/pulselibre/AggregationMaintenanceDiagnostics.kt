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
        val blockers: String
    )

    private fun store(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    fun start(context: Context, nowMs: Long = System.currentTimeMillis()) {
        store(context).edit().putString(STATUS, "running").putLong(STARTED, nowMs)
            .putLong(FINISHED, 0).putInt(FAILURES, 0).putString(LAST_FAILURE, "")
            .putInt(FIT_DELETED, 0).putInt(EXAMINED, 0).putInt(SKIPPED, 0)
            .putString(BLOCKERS, "").apply()
    }

    fun recordSelectiveRetention(context: Context, report: AggregationMaintenance.SelectiveRetentionReport) {
        store(context).edit().putInt(FIT_DELETED, report.deleted).putInt(EXAMINED, report.examinedDays)
            .putInt(SKIPPED, report.skippedDays)
            .putString(BLOCKERS, report.blockers.entries.joinToString(", ") { "${it.key}:${it.value}" })
            .apply()
    }

    /** Store only the stage and exception type; exception messages may contain user data. */
    fun recordFailure(context: Context, stage: String, error: Exception) {
        val p = store(context)
        p.edit().putInt(FAILURES, p.getInt(FAILURES, 0) + 1)
            .putString(LAST_FAILURE, "$stage (${error.javaClass.simpleName})").apply()
    }

    fun finish(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val p = store(context)
        val partial = p.getInt(FAILURES, 0) > 0 || p.getInt(SKIPPED, 0) > 0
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
            p.getString(BLOCKERS, "") ?: "")
    }
}

package de.pulselibre

import android.content.SharedPreferences

/**
 * #737: last activity status the band reported during a history download, kept so the device tab and the overview can
 * show "activity running" between downloads. Only codes seen in a report are stored; an answered subscription without
 * any state means "no activity" (the band sends 30.3 only while an activity exists, S10 run 28.11.2026).
 */
object BandActivityStore {
    const val PREFS = "band_activity"
    private const val KEY_CODE = "code"
    private const val KEY_AT = "at_ms"
    const val NONE = 0
    /** A stale "running" is not shown: the band may have been stopped on the wrist without a new download. */
    const val MAX_AGE_MS = 6L * 60 * 60 * 1000

    /** State code from a sync report: the number, [NONE] for "subscribed", null if the report says nothing. */
    fun fromReport(report: String): Int? {
        val value = Regex("bandActivity=([^,;\\s]+)").find(report)?.groupValues?.get(1) ?: return null
        return value.toIntOrNull() ?: if (value == "subscribed") NONE else null
    }

    /** #791: once the save command went out the activity is finished, even if the last state seen was 1 or 5. */
    fun codeToStore(report: String): Int? = if (report.contains("activityEnd=save-sent")) READY else fromReport(report)

    /** #791: a state seen live by the recorder (30.2 without state = [NONE], or a 30.3 code). */
    fun recordCode(prefs: SharedPreferences, code: Int, nowMs: Long) {
        prefs.edit().putInt(KEY_CODE, code).putLong(KEY_AT, nowMs).apply()
    }

    fun record(prefs: SharedPreferences, report: String, nowMs: Long) {
        val code = codeToStore(report) ?: return
        prefs.edit().putInt(KEY_CODE, code).putLong(KEY_AT, nowMs).apply()
    }

    /**
     * True while the last known state is an unfinished activity. Observed: 3 running, 9 running (walk, S10 28.11.2026),
     * 1 stopped, 5 saving; only 4 (saved/ready) and "no state" mean finished. Unknown codes count as running.
     */
    fun isActive(code: Int?, atMs: Long, nowMs: Long): Boolean =
        code != null && code != NONE && code != READY && nowMs - atMs in 0..MAX_AGE_MS

    const val READY = 4

    fun isActive(prefs: SharedPreferences, nowMs: Long, maxAgeMs: Long = MAX_AGE_MS): Boolean {
        val code = if (prefs.contains(KEY_CODE)) prefs.getInt(KEY_CODE, NONE) else null
        val at = prefs.getLong(KEY_AT, 0L)
        return isActive(code, at, nowMs) && nowMs - at <= maxAgeMs
    }

    /** With the recorder running the state is re-confirmed every 10 min, so an older "running" is stale. */
    const val LIVE_MAX_AGE_MS = 20L * 60_000L

    fun isActiveNow(context: android.content.Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val recording = RecorderStatus.isRunning(context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, android.content.Context.MODE_PRIVATE), nowMs)
        return isActive(context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE), nowMs, if (recording) LIVE_MAX_AGE_MS else MAX_AGE_MS)
    }

    fun code(prefs: SharedPreferences): Int? = if (prefs.contains(KEY_CODE)) prefs.getInt(KEY_CODE, NONE) else null
    fun atMs(prefs: SharedPreferences): Long = prefs.getLong(KEY_AT, 0L)
}

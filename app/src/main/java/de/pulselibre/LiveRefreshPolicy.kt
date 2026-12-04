package de.pulselibre

/**
 * When the polled overview and history reload while live readings arrive (about one per second).
 * New data reloads after a minimum interval; without new data they still reload every [IDLE_MS] so relative times stay
 * correct. A forced refresh (interval reset to 0) is always due.
 */
internal object LiveRefreshPolicy {
    /** Overview tiles: current values, cheap queries. */
    const val DASHBOARD_MIN_MS = 5_000L
    /** History: 30-day summary over unified_measurements plus band series, the most expensive screen. */
    const val HISTORY_MIN_MS = 15_000L
    const val IDLE_MS = 30_000L

    fun due(newData: Boolean, sinceLastMs: Long, minIntervalMs: Long, idleMs: Long = IDLE_MS): Boolean =
        (newData && sinceLastMs >= minIntervalMs) || sinceLastMs >= idleMs
}

/**
 * Owner 04.12.2026: how often the History tab reloads while it is open, configurable in the settings.
 * With new data at most every [newDataMinutes] (default 5), without new data every [idleMinutes] (default 15).
 */
object HistoryRefreshSettings {
    const val KEY_NEW_DATA = "history_refresh_new_data_min"
    const val KEY_IDLE = "history_refresh_idle_min"
    const val DEFAULT_NEW_DATA = 5
    const val DEFAULT_IDLE = 15
    val NEW_DATA_CHOICES = listOf(1, 2, 5, 10, 15, 30)
    val IDLE_CHOICES = listOf(5, 10, 15, 30, 60)

    private fun prefs(context: android.content.Context) =
        context.getSharedPreferences(SpO2DisplaySettings.STORE, android.content.Context.MODE_PRIVATE)
    fun newDataMinutes(context: android.content.Context): Int =
        prefs(context).getInt(KEY_NEW_DATA, DEFAULT_NEW_DATA).takeIf { it in NEW_DATA_CHOICES } ?: DEFAULT_NEW_DATA
    fun idleMinutes(context: android.content.Context): Int =
        prefs(context).getInt(KEY_IDLE, DEFAULT_IDLE).takeIf { it in IDLE_CHOICES } ?: DEFAULT_IDLE
    fun saveNewData(context: android.content.Context, minutes: Int) { require(minutes in NEW_DATA_CHOICES); prefs(context).edit().putInt(KEY_NEW_DATA, minutes).apply() }
    fun saveIdle(context: android.content.Context, minutes: Int) { require(minutes in IDLE_CHOICES); prefs(context).edit().putInt(KEY_IDLE, minutes).apply() }
}

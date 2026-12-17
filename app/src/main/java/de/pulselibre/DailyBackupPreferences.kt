package de.pulselibre

import android.content.Context
import android.net.Uri

/** Durable user choices and device-local SAF/runtime state for #919. */
object DailyBackupPreferences {
    const val STORE = "daily_backup"
    const val KEY_ENABLED = "enabled"
    const val KEY_TREE_URI = "tree_uri"
    const val KEY_HOUR = "hour"
    const val KEY_MINUTE = "minute"
    const val KEY_MODE = "mode"
    const val KEY_KEEP_COUNT = "keep_count"
    const val KEY_MANAGED_URIS = "managed_uris"
    const val KEY_MANAGED_TREE_URI = "managed_tree_uri"
    const val KEY_PENDING_URI = "pending_uri"
    const val KEY_LAST_SUCCESS_MS = "last_success_ms"
    const val KEY_LAST_ERROR = "last_error_code"
    private val FOLDER_ERRORS = setOf("permission", "folder")
    const val KEY_NEXT_RUN_MS = "next_run_ms"
    const val KEY_LAST_ERROR_DETAIL = "last_error_detail"
    const val KEY_LAST_ERROR_AT_MS = "last_error_at_ms"

    data class State(
        val settings: DailyBackupPolicy.Settings,
        val treeUri: Uri?,
        val lastSuccessMs: Long?,
        val lastErrorCode: String?,
        val nextRunMs: Long?,
        val lastErrorDetail: String? = null,
        val lastErrorAtMs: Long? = null,
    )

    private fun prefs(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    fun read(context: Context): State {
        val p = prefs(context)
        val mode = runCatching { DailyBackupPolicy.Mode.valueOf(p.getString(KEY_MODE, null) ?: "CONTINUOUS") }
            .getOrDefault(DailyBackupPolicy.Mode.CONTINUOUS)
        val settings = DailyBackupPolicy.Settings(
            enabled = p.getBoolean(KEY_ENABLED, false),
            hour = p.getInt(KEY_HOUR, 2).coerceIn(0, 23),
            minute = p.getInt(KEY_MINUTE, 0).coerceIn(0, 59),
            mode = mode,
            keepCount = p.getInt(KEY_KEEP_COUNT, DailyBackupPolicy.DEFAULT_KEEP_COUNT)
                .coerceIn(DailyBackupPolicy.MIN_KEEP_COUNT, DailyBackupPolicy.MAX_KEEP_COUNT)
        )
        val treeUri = p.getString(KEY_TREE_URI, null)?.let(Uri::parse)
        return State(settings, treeUri,
            p.getLong(KEY_LAST_SUCCESS_MS, -1L).takeIf { it >= 0L },
            p.getString(KEY_LAST_ERROR, null),
            p.getLong(KEY_NEXT_RUN_MS, -1L).takeIf { it >= 0L },
            p.getString(KEY_LAST_ERROR_DETAIL, null),
            p.getLong(KEY_LAST_ERROR_AT_MS, -1L).takeIf { it >= 0L })
    }

    fun saveSettings(context: Context, settings: DailyBackupPolicy.Settings) {
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, settings.enabled)
            .putInt(KEY_HOUR, settings.hour)
            .putInt(KEY_MINUTE, settings.minute)
            .putString(KEY_MODE, settings.mode.name)
            .putInt(KEY_KEEP_COUNT, settings.keepCount)
            .apply()
    }

    /**
     * A newly chosen folder resolves an earlier folder or permission error; otherwise that stale
     * error (for example one restored together with the settings) is shown until the next
     * successful backup even though the folder is writable again.
     */
    fun saveTreeUri(context: Context, uri: Uri?) {
        val editor = prefs(context).edit().putString(KEY_TREE_URI, uri?.toString())
        if (uri != null && prefs(context).getString(KEY_LAST_ERROR, null) in FOLDER_ERRORS) {
            editor.remove(KEY_LAST_ERROR).remove(KEY_LAST_ERROR_DETAIL).remove(KEY_LAST_ERROR_AT_MS)
        }
        editor.apply()
    }

    internal fun managedUris(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_MANAGED_URIS, emptySet())?.toSet().orEmpty()

    internal fun managedTreeUri(context: Context): String? = prefs(context).getString(KEY_MANAGED_TREE_URI, null)

    internal fun setManagedUris(context: Context, tree: Uri, uris: Set<String>) {
        prefs(context).edit().putString(KEY_MANAGED_TREE_URI, tree.toString())
            .putStringSet(KEY_MANAGED_URIS, uris.toSet()).apply()
    }

    internal fun pendingUri(context: Context): Uri? =
        prefs(context).getString(KEY_PENDING_URI, null)?.let(Uri::parse)

    internal fun setPendingUri(context: Context, uri: Uri?) {
        prefs(context).edit().putString(KEY_PENDING_URI, uri?.toString()).apply()
    }

    internal fun recordSuccess(context: Context, atMs: Long, nextRunMs: Long?) {
        prefs(context).edit().putLong(KEY_LAST_SUCCESS_MS, atMs).remove(KEY_LAST_ERROR)
            .remove(KEY_LAST_ERROR_DETAIL).remove(KEY_LAST_ERROR_AT_MS)
            .putLong(KEY_NEXT_RUN_MS, nextRunMs ?: -1L).apply()
    }

    internal fun recordNextRun(context: Context, atMs: Long) {
        prefs(context).edit().putLong(KEY_NEXT_RUN_MS, atMs).apply()
    }

    internal fun recordError(context: Context, code: String, nextRunMs: Long? = null, detail: String? = null) {
        require(code in setOf("permission", "folder", "storage", "validation", "busy", "unknown"))
        prefs(context).edit().putString(KEY_LAST_ERROR, code)
            .putString(KEY_LAST_ERROR_DETAIL, detail?.take(200))
            .putLong(KEY_LAST_ERROR_AT_MS, System.currentTimeMillis())
            .putLong(KEY_NEXT_RUN_MS, nextRunMs ?: -1L).apply()
    }

    internal fun hasPersistedWritePermission(context: Context, uri: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
}

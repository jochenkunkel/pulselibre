package de.pulselibre

import android.content.SharedPreferences

/**
 * Persistent fail-closed barrier for storage-loss and recorder close-failure recovery.
 *
 * This is intentionally separate from the user-acknowledgeable warning latch. Acknowledging a warning
 * must not authorize an automatic BLE reconnect. Only a new, explicit user-start may clear this barrier.
 * If a durable SharedPreferences commit fails, the process-local fallback keeps starts fail-closed until a
 * successful explicit-start clear can be committed; a process restart then relies only on what was actually persisted.
 */
internal object RecorderStorageRecoveryGate {
    const val KEY_REQUIRED = "storage_recovery_required"
    const val KEY_DIAGNOSTIC_CODE = "storage_recovery_diagnostic_code"
    const val KEY_DIAGNOSTIC_AT_MS = "storage_recovery_diagnostic_at_ms"
    /** Stable diagnostic code for a failed physical close of the R1 recorder event-line store. */
    const val DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED = "R1_EVENT_STORE_CLOSE_FAILED"

    @Volatile private var inProcessFallbackRequired = false
    @Volatile private var inProcessFallbackDiagnosticCode: String? = null

    fun isRequired(prefs: SharedPreferences): Boolean =
        inProcessFallbackRequired || prefs.getBoolean(KEY_REQUIRED, false)

    fun diagnosticCode(prefs: SharedPreferences): String? =
        inProcessFallbackDiagnosticCode
            ?: if (prefs.getBoolean(KEY_REQUIRED, false)) prefs.getString(KEY_DIAGNOSTIC_CODE, null) else null

    /** Publish the in-process barrier before the service posts any cancellable main-thread work. */
    fun require(prefs: SharedPreferences): Boolean {
        val committed = prefs.edit().putBoolean(KEY_REQUIRED, true).commit()
        if (!committed) {
            inProcessFallbackRequired = true
            if (inProcessFallbackDiagnosticCode == null) {
                inProcessFallbackDiagnosticCode = prefs.getString(KEY_DIAGNOSTIC_CODE, null)
            }
        }
        return committed
    }

    /**
     * Persist the recovery gate and stable close-failure diagnostic code. Returns whether the preferences commit
     * succeeded; on failure the in-process fallback still blocks automatic starts until a successful explicit start.
     */
    fun recordCloseFailure(prefs: SharedPreferences, atMs: Long = System.currentTimeMillis()): Boolean {
        val committed = prefs.edit()
            .putBoolean(KEY_REQUIRED, true)
            .putString(KEY_DIAGNOSTIC_CODE, DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED)
            .putLong(KEY_DIAGNOSTIC_AT_MS, atMs)
            .commit()
        if (committed) {
            // The durable preferences now carry the gate; avoid a stale process-only barrier from an earlier failure.
            inProcessFallbackRequired = false
            inProcessFallbackDiagnosticCode = null
        } else {
            inProcessFallbackRequired = true
            inProcessFallbackDiagnosticCode = DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED
        }
        return committed
    }

    /** Called only after the service has recognized an explicitly user-confirmed Start action. */
    fun authorizeExplicitStart(prefs: SharedPreferences): Boolean {
        val previousCode = diagnosticCode(prefs)
        val previousAt = prefs.getLong(KEY_DIAGNOSTIC_AT_MS, -1L)
        if (prefs.edit()
                .putBoolean(KEY_REQUIRED, false)
                .remove(KEY_DIAGNOSTIC_CODE)
                .remove(KEY_DIAGNOSTIC_AT_MS)
                .commit()
        ) {
            inProcessFallbackRequired = false
            inProcessFallbackDiagnosticCode = null
            return true
        }
        // SharedPreferences may update its in-process map before disk I/O. Restore fail-closed in memory if the
        // explicit clear could not be durably committed, so process recreation cannot be treated as authorized.
        val restore = prefs.edit().putBoolean(KEY_REQUIRED, true)
        if (previousCode != null) restore.putString(KEY_DIAGNOSTIC_CODE, previousCode) else restore.remove(KEY_DIAGNOSTIC_CODE)
        if (previousAt >= 0L) restore.putLong(KEY_DIAGNOSTIC_AT_MS, previousAt) else restore.remove(KEY_DIAGNOSTIC_AT_MS)
        restore.commit()
        inProcessFallbackRequired = true
        inProcessFallbackDiagnosticCode = previousCode
        return false
    }

    fun allowsStart(recoveryRequired: Boolean, explicitUserStart: Boolean): Boolean =
        !recoveryRequired || explicitUserStart

    fun allowsAutomaticRestartAfterDrain(recoveryRequired: Boolean, restartRequested: Boolean): Boolean =
        restartRequested && !recoveryRequired
}

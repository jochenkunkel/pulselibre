package de.pulselibre

import android.content.SharedPreferences

/**
 * Persistent fail-closed barrier for storage-loss recovery.
 *
 * This is intentionally separate from the user-acknowledgeable warning latch. Acknowledging a warning
 * must not authorize an automatic BLE reconnect. Only a new, explicit user-start may clear this barrier.
 */
internal object RecorderStorageRecoveryGate {
    const val KEY_REQUIRED = "storage_recovery_required"

    fun isRequired(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_REQUIRED, false)

    /** Publish the in-process barrier before the service posts any cancellable main-thread work. */
    fun require(prefs: SharedPreferences): Boolean =
        prefs.edit().putBoolean(KEY_REQUIRED, true).commit()

    /** Called only after the service has recognized an explicitly user-confirmed Start action. */
    fun authorizeExplicitStart(prefs: SharedPreferences): Boolean {
        if (prefs.edit().putBoolean(KEY_REQUIRED, false).commit()) return true
        // SharedPreferences updates its in-process map before disk I/O. Restore fail-closed in memory if the
        // explicit clear could not be durably committed, so process recreation cannot be treated as authorized.
        prefs.edit().putBoolean(KEY_REQUIRED, true).commit()
        return false
    }

    fun allowsStart(recoveryRequired: Boolean, explicitUserStart: Boolean): Boolean =
        !recoveryRequired || explicitUserStart

    fun allowsAutomaticRestartAfterDrain(recoveryRequired: Boolean, restartRequested: Boolean): Boolean =
        restartRequested && !recoveryRequired
}

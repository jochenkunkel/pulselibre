package de.pulselibre

import android.content.Context

/**
 * Opt-in setting "Aufzeichnung beim App-Start automatisch starten".
 *
 * Default is OFF: starting the recording service actively connects to the band, so it needs the user's explicit choice.
 * The flag lives in its own store (not in the profile) so that "Profil löschen" does not silently change it.
 * Only the decision to *start* the existing service is made here; the service itself is not touched.
 */
object AutoStartRecording {
    private const val STORE = "recording_settings"
    private const val KEY = "auto_start_on_app_launch"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun save(context: Context, enabled: Boolean) {
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply()
    }

    /**
     * "Already running" for the autostart decision (#212). The recorder flag + heartbeat survive a process kill for up to
     * [RecorderStatus.STALE_AFTER_MS] (e.g. Android force-stops the service on an app update), so they alone must not block
     * a fresh start: the service has to be alive as well.
     */
    fun isAlreadyRunning(recorderFlagFresh: Boolean, serviceAlive: Boolean): Boolean = recorderFlagFresh && serviceAlive

    /** True when the recording service is actually alive in this app (own services only; works on API 26+). */
    @Suppress("DEPRECATION")
    fun isServiceAlive(context: Context): Boolean = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        am.getRunningServices(Int.MAX_VALUE).any { it.service.className == CirqaContinuousRecordingService::class.java.name }
    } catch (_: Exception) { false }

    /**
     * Pure decision, unit-tested. Starts only on a fresh app launch (not on rotation / recreate), only when all
     * permissions are already granted and Bluetooth is already on (the app never turns Bluetooth on itself or asks
     * for permissions here), and never twice if the service is already running.
     */
    fun shouldStart(enabled: Boolean, freshLaunch: Boolean, permissionsGranted: Boolean,
                    bluetoothOn: Boolean, alreadyRunning: Boolean, storageRecoveryRequired: Boolean = false): Boolean =
        enabled && freshLaunch && permissionsGranted && bluetoothOn && !alreadyRunning && !storageRecoveryRequired

    /**
     * #1049: decision when the app comes back to the foreground without a fresh launch. A full recording that is not alive
     * any more (Android ended the service, the process was killed in the background) is started again when auto-start is
     * on or the full recording was interrupted. A stop the user chose, a paused sync, an exclusive restore, missing
     * permissions / Bluetooth and an already alive service always win.
     */
    fun shouldResume(enabled: Boolean, interruptedFull: Boolean, userStopped: Boolean, resumeAfterSync: Boolean,
                      restoreExclusive: Boolean, permissionsGranted: Boolean, bluetoothOn: Boolean,
                      serviceAlive: Boolean, storageRecoveryRequired: Boolean = false): Boolean =
        (enabled || interruptedFull) && !userStopped && !resumeAfterSync && !restoreExclusive &&
            permissionsGranted && bluetoothOn && !serviceAlive && !storageRecoveryRequired

    /** #1049: a full recording is alive only when the service runs and is not in watcher / visible-realtime mode. */
    fun isFullRecordingAlive(context: Context): Boolean {
        val p = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        return isServiceAlive(context) && !p.getBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, false) &&
            !p.getBoolean(CirqaContinuousRecordingService.KEY_VISIBLE_REALTIME, false)
    }

    /** #1049: true when the user wanted the full recording and did not stop it (survives reboot and process death). */
    fun fullRecordingWanted(context: Context): Boolean {
        val p = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        return p.getBoolean(CirqaContinuousRecordingService.KEY_FULL_WANTED, false) &&
            !p.getBoolean(CirqaContinuousRecordingService.KEY_USER_STOPPED, false)
    }
}

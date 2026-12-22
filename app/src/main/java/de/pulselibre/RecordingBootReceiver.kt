package de.pulselibre

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * #1049: a phone restart ends the recording service; nothing brought the full recording back until the user started it
 * by hand. After boot the full recording is started again when the user wanted it (or auto-start is on) and did not stop
 * it, permissions are granted and Bluetooth is on. The connectedDevice foreground service may be started from
 * BOOT_COMPLETED. Android may still refuse; then the next app open restores it ([MainActivity] onResume).
 */
class RecordingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try { remember(app, intent.action ?: "", restore(app)) } catch (_: Exception) { } finally { pending.finish() }
        }.start()
    }

    /** Decision with its reason; waits up to [BT_WAIT_MS] because Bluetooth is often still starting at boot (S10 08.12.). */
    private fun restore(context: Context): String {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        if (RecorderStorageRecoveryGate.isRequired(prefs)) return "storage_recovery_required"
        if (!AutoStartRecording.isEnabled(context) && !AutoStartRecording.fullRecordingWanted(context)) return "not_wanted"
        if (prefs.getBoolean(CirqaContinuousRecordingService.KEY_USER_STOPPED, false)) return "user_stopped"
        val granted = Build.VERSION.SDK_INT < 31 || (
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED)
        if (!granted) return "no_permission"
        val deadline = android.os.SystemClock.elapsedRealtime() + BT_WAIT_MS
        while (!bluetoothOn(context)) {
            if (android.os.SystemClock.elapsedRealtime() > deadline) return "bluetooth_off"
            Thread.sleep(500)
        }
        if (AutoStartRecording.isFullRecordingAlive(context)) return "already_running"
        return try {
            androidx.core.content.ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java).setAction(CirqaContinuousRecordingService.ACTION_START))
            "started"
        } catch (e: Exception) {
            // refused by Android (background start limits): the app restores it on the next open
            "refused_" + e.javaClass.simpleName
        }
    }

    private fun bluetoothOn(context: Context): Boolean = try {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true
    } catch (_: SecurityException) { false }

    /** Stored in the backed-up recording settings so a backup shows what happened after the last restart or update. */
    private fun remember(context: Context, action: String, result: String) {
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST, "${System.currentTimeMillis()} ${action.substringAfterLast('.')} $result").apply()
    }

    companion object {
        private const val STORE = "recording_settings"
        const val KEY_LAST = "boot_restore_last"
        private const val BT_WAIT_MS = 8_000L
    }
}

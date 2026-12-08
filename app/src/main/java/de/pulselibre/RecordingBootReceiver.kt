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
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val granted = Build.VERSION.SDK_INT < 31 || (
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED)
        val btOn = try {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true
        } catch (_: SecurityException) { false }
        if (!AutoStartRecording.shouldResume(
                enabled = AutoStartRecording.isEnabled(context),
                interruptedFull = AutoStartRecording.fullRecordingWanted(context),
                userStopped = prefs.getBoolean(CirqaContinuousRecordingService.KEY_USER_STOPPED, false),
                resumeAfterSync = false, restoreExclusive = false,
                permissionsGranted = granted, bluetoothOn = btOn,
                serviceAlive = AutoStartRecording.isFullRecordingAlive(context))) return
        try {
            androidx.core.content.ContextCompat.startForegroundService(context,
                Intent(context, CirqaContinuousRecordingService::class.java).setAction(CirqaContinuousRecordingService.ACTION_START))
        } catch (_: Exception) {
            // refused by Android (background start limits): the app restores it on the next open
        }
    }
}

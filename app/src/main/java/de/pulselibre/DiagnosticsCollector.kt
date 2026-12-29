package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import java.io.File

/** Gathers [DiagnosticsSnapshot] without any BLE access or side effects. Call on a worker thread. */
internal object DiagnosticsCollector {
    fun collect(context: Context, nowMs: Long = System.currentTimeMillis()): DiagnosticsSnapshot {
        // Explicit worker-thread flush points before exporting counters; failures stay visible in summary.
        GenericProvenanceMigrationDiagnostics.retryPendingPersistence(context)
        WearableCanonicalDiagnostics.flush(context)
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val flagFresh = RecorderStatus.isRunning(prefs, nowMs)
        val serviceAlive = AutoStartRecording.isServiceAlive(context)
        val lastReading = prefs.getLong(CirqaContinuousRecordingService.KEY_LAST_READING_MS, -1L).takeIf { it in 0..nowMs }
        val heartbeat = prefs.getLong(CirqaContinuousRecordingService.KEY_HEARTBEAT_MS, -1L).takeIf { it in 0..nowMs }
        val diagnostics = DatabaseSqliteDiagnosticsReadPort(context).read()
        val fitDir = File(context.filesDir, "verified_fit")
        val importDiagnostics = FitImportDiagnosticsReader.collect(
            journalDir = File(context.filesDir, "fit_import_queue"),
            originalsDir = fitDir,
            database = diagnostics,
            nowMs = nowMs
        )
        val inventory = try {
            CirqaFitOfflineInventory.inspect(fitDir, diagnostics.sampleIds, diagnostics.sourceHashes,
                diagnostics.databaseAvailable).redactedText()
        } catch (_: Exception) {
            "FIT Offline-Inventur nicht verfügbar (Verzeichnis oder Datenbank nicht lesbar)."
        }
        val fitFiles = fitDir.listFiles()?.filter { it.isFile && it.name.endsWith(".fit") } ?: emptyList()
        fun granted(permission: String) = ActivityCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        val bt = try {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter?.isEnabled
        } catch (_: SecurityException) { null }
        return DiagnosticsSnapshot(
            appVersion = try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" },
            androidRelease = Build.VERSION.RELEASE, sdkInt = Build.VERSION.SDK_INT, deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            dbIntegrity = diagnostics.integrity, dbBytes = diagnostics.databaseBytes, tableCounts = diagnostics.tableCounts,
            verifiedFitFiles = fitFiles.size, verifiedFitBytes = fitFiles.sumOf { it.length() },
            recorderFlagFresh = flagFresh, serviceAlive = serviceAlive,
            lastReadingAgeSeconds = lastReading?.let { (nowMs - it) / 1000 }, heartbeatAgeSeconds = heartbeat?.let { (nowMs - it) / 1000 },
            bluetoothEnabled = bt,
            permissionConnect = Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT),
            permissionScan = Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_SCAN),
            permissionNotifications = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS),
            fitInventory = inventory,
            lastStall = DashboardWorkerWatch.lastStall(context),
            provenanceMigration = GenericProvenanceMigrationDiagnostics.summary(context),
            canonicalIntegration = WearableCanonicalDiagnostics.summary(context),
            recorderQueue = RecorderLiveQueueDiagnosticsFormat.report(
                RecorderLiveQueueDiagnosticsStore.read(context, recorderServiceAlive = flagFresh && serviceAlive)
            ),
            fitImport = importDiagnostics,
            capturedAtMs = nowMs
        )
    }
}

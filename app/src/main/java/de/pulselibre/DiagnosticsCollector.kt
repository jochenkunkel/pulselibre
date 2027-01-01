package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.CancellationSignal
import android.os.Build
import androidx.core.app.ActivityCompat
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Gathers [DiagnosticsSnapshot] without any BLE access or side effects. Call on a worker thread. */
internal object DiagnosticsCollector {
    internal const val DEFAULT_DATABASE_READ_TIMEOUT_MS = 1_500L

    /**
     * Single daemon worker for the database portion. A blocked SQLite call cannot hold the whole export: the
     * export returns bounded recorder/SharedPreferences data and marks database fields unavailable. While a
     * previous database read is still stuck, later exports do not queue additional database work.
     */
    private val databaseReadExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "diagnostics-database-read").apply { isDaemon = true }
    }
    private val databaseReadBusy = AtomicBoolean(false)
    private val databaseReadOwner = AtomicReference<Any?>(null)

    fun collect(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        databaseReadTimeoutMs: Long = DEFAULT_DATABASE_READ_TIMEOUT_MS,
        databaseRead: ((CancellationSignal) -> DatabaseDiagnosticsData)? = null,
    ): DiagnosticsSnapshot {
        // Explicit worker-thread flush points before exporting counters; failures stay visible in summary.
        GenericProvenanceMigrationDiagnostics.retryPendingPersistence(context)
        WearableCanonicalDiagnostics.flush(context)
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val flagFresh = RecorderStatus.isRunning(prefs, nowMs)
        val serviceAlive = AutoStartRecording.isServiceAlive(context)
        val lastReading = prefs.getLong(CirqaContinuousRecordingService.KEY_LAST_READING_MS, -1L).takeIf { it in 0..nowMs }
        val heartbeat = prefs.getLong(CirqaContinuousRecordingService.KEY_HEARTBEAT_MS, -1L).takeIf { it in 0..nowMs }
        val currentGenerationFingerprint = prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null)
            ?.let { RecorderLiveQueueDiagnosticsStore.fingerprint(it) }
        // Capture recorder freshness/liveness/snapshot BEFORE a potentially slow database check so the export
        // does not mix a fresh service-liveness sample with a much later recorder snapshot (F18-07).
        val recorderQueue = readRecorderQueue(context, flagFresh, serviceAlive, currentGenerationFingerprint)
        val diagnostics = readBoundedDatabaseDiagnostics(context, databaseReadTimeoutMs, databaseRead)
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
            dbStatus = diagnostics.state, tableCountsKnown = diagnostics.tableCountsKnown,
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
            recorderQueue = recorderQueue,
            fitImport = importDiagnostics,
            capturedAtMs = nowMs
        )
    }

    /**
     * Lightweight recorder-only refresh path for future UI wiring (Agent 3): no database access, no quick_check,
     * no counts/FIT inventory, no WriteGate/store lock. Captures liveness, freshness and queue snapshot together.
     */
    fun collectRecorderQueue(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val flagFresh = RecorderStatus.isRunning(prefs, nowMs)
        val serviceAlive = AutoStartRecording.isServiceAlive(context)
        val currentGenerationFingerprint = prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null)
            ?.let { RecorderLiveQueueDiagnosticsStore.fingerprint(it) }
        return readRecorderQueue(context, flagFresh, serviceAlive, currentGenerationFingerprint)
    }

    private fun readRecorderQueue(
        context: Context,
        flagFresh: Boolean,
        serviceAlive: Boolean,
        currentGenerationFingerprint: String?,
    ): String = RecorderLiveQueueDiagnosticsFormat.report(
        RecorderLiveQueueDiagnosticsStore.read(
            context,
            recorderServiceAlive = flagFresh && serviceAlive,
            expectedGenerationFingerprint = currentGenerationFingerprint,
        )
    )

    private fun readBoundedDatabaseDiagnostics(
        context: Context,
        timeoutMs: Long,
        databaseRead: ((CancellationSignal) -> DatabaseDiagnosticsData)?,
    ): DatabaseDiagnosticsData {
        if (timeoutMs <= 0L) {
            return databaseUnavailable(
                "Datenbankprüfung nicht verfügbar (Zeitbudget deaktiviert)", DatabaseDiagnosticsState.TIMEOUT,
            )
        }
        if (!databaseReadBusy.compareAndSet(false, true)) {
            return databaseUnavailable(
                "Datenbankprüfung nicht verfügbar (vorherige Prüfung läuft noch oder ist blockiert)",
                DatabaseDiagnosticsState.BUSY,
            )
        }
        val signal = CancellationSignal()
        val read = databaseRead ?: { activeSignal ->
            DatabaseSqliteDiagnosticsReadPort(context).read(activeSignal)
        }
        val future = FutureTask { read(signal) }
        databaseReadExecutor.execute {
            try {
                future.run()
            } finally {
                // Only the real task end releases the single worker; timeout/cancel never does this early.
                databaseReadBusy.set(false)
            }
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Marking the Future is not an interrupt; the signal asks SQLite to interrupt the active query.
            future.cancel(false)
            cancelSignalQuietly(signal)
            databaseUnavailable(
                "Datenbankprüfung nicht verfügbar (Zeitbudget ${timeoutMs} ms überschritten; Datenbank blockiert oder langsam)",
                DatabaseDiagnosticsState.TIMEOUT,
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(false)
            cancelSignalQuietly(signal)
            databaseUnavailable("Datenbankprüfung abgebrochen (Thread unterbrochen)", DatabaseDiagnosticsState.CANCELLED)
        } catch (_: ExecutionException) {
            if (signal.isCanceled) {
                databaseUnavailable(
                    "Datenbankprüfung abgebrochen (Zeitbudget ${timeoutMs} ms überschritten)",
                    DatabaseDiagnosticsState.TIMEOUT,
                )
            } else {
                databaseUnavailable(
                    "Datenbankprüfung nicht verfügbar (Prüfung fehlgeschlagen)",
                    DatabaseDiagnosticsState.UNAVAILABLE,
                )
            }
        } catch (_: Exception) {
            if (signal.isCanceled) {
                databaseUnavailable(
                    "Datenbankprüfung abgebrochen (Zeitbudget ${timeoutMs} ms überschritten)",
                    DatabaseDiagnosticsState.TIMEOUT,
                )
            } else {
                databaseUnavailable(
                    "Datenbankprüfung nicht verfügbar", DatabaseDiagnosticsState.UNAVAILABLE,
                )
            }
        }
    }

    private fun cancelSignalQuietly(signal: CancellationSignal) {
        try {
            signal.cancel()
        } catch (_: Exception) {
            // Cancel is best effort and must not turn a bounded export into a failure.
        }
    }

    private fun databaseUnavailable(
        integrity: String,
        state: DatabaseDiagnosticsState,
    ) = DatabaseDiagnosticsData(integrity = integrity, state = state, tableCountsKnown = false, databaseBytes = null)

    /**
     * Bounded read-only lookup of one recorder event identity. Reuses the same single daemon worker and busy gate as
     * [collect]: while any database diagnostic read is stuck, a new lookup returns BUSY instead of queueing a second
     * native SQLite call. Timeout cancels the signal and returns TIMEOUT; the worker stays busy until the real task end.
     */
    fun lookupEventPersistence(
        context: Context,
        lineSha256: String?,
        timeoutMs: Long = DEFAULT_DATABASE_READ_TIMEOUT_MS,
        read: EventPersistenceReadPort? = null,
    ): EventPersistenceResult {
        val key = EventPersistenceIdentity.normalizeLineSha256(lineSha256)
            ?: return EventPersistenceResult(EventPersistenceStatus.UNAVAILABLE, "invalid_key")
        if (timeoutMs <= 0L) {
            return EventPersistenceResult(EventPersistenceStatus.TIMEOUT, "budget_disabled")
        }
        if (!databaseReadBusy.compareAndSet(false, true)) {
            return EventPersistenceResult(EventPersistenceStatus.BUSY, "previous_read_active")
        }
        val readToken = Any()
        databaseReadOwner.set(readToken)
        fun releaseOwnedRead(token: Any) {
            // An old wrapper finally must never clear busy after a newer lookup has already acquired the worker.
            if (databaseReadOwner.compareAndSet(token, null)) databaseReadBusy.set(false)
        }
        val signal = CancellationSignal()
        val port = read ?: DatabaseEventPersistenceReadPort(context)
        val future = FutureTask {
            try {
                port.lookup(key, signal)
            } finally {
                // The real read end releases the shared worker before the result is visible; a timeout that
                // returns early leaves busy set until this callable actually returns.
                releaseOwnedRead(readToken)
            }
        }
        databaseReadExecutor.execute {
            try {
                future.run()
            } finally {
                // Covers a task cancelled before the callable starts; never releases a still-running read early.
                releaseOwnedRead(readToken)
            }
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(false)
            cancelSignalQuietly(signal)
            EventPersistenceResult(EventPersistenceStatus.TIMEOUT, "timeout")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(false)
            cancelSignalQuietly(signal)
            EventPersistenceResult(EventPersistenceStatus.CANCELLED, "interrupted")
        } catch (_: ExecutionException) {
            if (signal.isCanceled) {
                EventPersistenceResult(EventPersistenceStatus.TIMEOUT, "timeout")
            } else {
                EventPersistenceResult(EventPersistenceStatus.UNAVAILABLE, "read_failed")
            }
        } catch (_: Exception) {
            if (signal.isCanceled) {
                EventPersistenceResult(EventPersistenceStatus.TIMEOUT, "timeout")
            } else {
                EventPersistenceResult(EventPersistenceStatus.UNAVAILABLE, "read_failed")
            }
        }
    }

    /**
     * AP17.9 user-facing lookup: resolves an internal recorder task reference to the exact stored line identity
     * without exposing or accepting a SHA-256 key from the UI. Missing, expired, disabled or not-yet-confirmed
     * references return UNKNOWN and never reach SQLite. The shared worker/CancellationSignal/BUSY semantics of
     * [lookupEventPersistence] stay unchanged.
     */
    fun lookupRecorderPersistenceReference(
        context: Context,
        referenceId: Long,
        timeoutMs: Long = DEFAULT_DATABASE_READ_TIMEOUT_MS,
        read: EventPersistenceReadPort? = null,
    ): EventPersistenceResult {
        val resolved = RecorderPersistenceReferenceTracker.resolveReference(referenceId)
        val key = resolved.lineSha256
        if (key == null) {
            return EventPersistenceResult(
                EventPersistenceStatus.UNKNOWN,
                resolved.unknownReason ?: "reference_unknown",
            )
        }
        val result = lookupEventPersistence(context, key, timeoutMs, read)
        RecorderPersistenceReferenceTracker.recordLookupResult(referenceId, result)
        return result
    }
}

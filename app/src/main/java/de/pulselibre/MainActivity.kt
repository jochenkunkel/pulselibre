Warning: truncated output (original token count: 30637)
Total output lines: 2016

package de.pulselibre

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.*
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.edit

class MainActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(AppLanguageSettings.wrap(newBase))
    private val handler = Handler(Looper.getMainLooper())
    private companion object {
        const val RECORDING_PAUSE_TIMEOUT_MS = 20_000L
        /** #791: one download this long after an activity ended; the band releases the file only then. */
        const val AFTER_ACTIVITY_DOWNLOAD_MS = 3 * 60_000L
        /** #801: device-status probe interval while the band lies off the wrist (charging state). */
        const val OFF_WRIST_PROBE_MS = 5 * 60_000L
        const val RECORDING_SETTLE_MS = 1_500L
    }
    /** One long-lived helper for the 1-second change poll instead of opening/closing the database every second (#114). */
    private val pollDatabase by lazy { CirqaDatabase(applicationContext) }
    private var dashboardRefresh: (() -> Unit)? = null
    private var connectionIndicatorRefresh: (() -> Unit)? = null
    private var cirqaLink = CirqaLinkStatus.Result(CirqaLinkStatus.Kind.UNAVAILABLE, false, "")
    private var historyRefresh: (() -> Unit)? = null
    private var refreshDailyFreshness: (() -> Unit)? = null
    private var refreshBandActivity: (() -> Unit)? = null
    private var activitiesRefresh: (() -> Unit)? = null
    private var logoRef: PulseLogoView? = null
    private var lastBandActivityRunning = false
    private var statusButtonRef: WearableStatusControl? = null
    /** #801: scrolls the device tab to the band-activity controls (end and save behind a confirmation). */
    private var showActivityControls: (() -> Unit)? = null
    /** #803/8: generation of the current logical history download. */
    private var downloadGeneration = 0
    /** #803/9: a short retry holds the recording paused; if the screen dies before it runs, the recording restarts. */
    private var pausedRetryPending = false
    private var activitiesRelease: (() -> Unit)? = null
    private var deviceOverviewRef: DeviceOverviewView? = null
    /** Re-reads the profile into the overview card; also needed after saving via the header settings button. */
    private var refreshBodyCardRef: (() -> Unit)? = null
    private var bodyBatteryAvatar: BodyProfileBatteryView? = null
    private var deviceStatsLoadedAt = 0L
    /** One bounded, read-only metadata query per visit to the "Geräte" tab (#142/#159). */
    private var deviceMetadataProbe: DeviceMetadataProbe? = null
    private var lastDeviceMetadataVisitAt = 0L
    private var dashboardVisible = true
    private var historyVisible = false
    private var devicesVisible = false
    private var debugDevicesVisible = false
    private var recorderRefresh: (() -> Unit)? = null
    private var dashboardPolling = false
    private var dashboardLastEventId = -1L
    private var dashboardLastRefreshAt = 0L
    private var historyLastEventId = -1L
    private var historyLastRefreshAt = 0L
    private val dashboardWorker = DashboardWorkerWatch.newDashboardWorker()
    private var historicalDownloadProbe: CirqaMlHandshakeProbe? = null
    private var historicalSyncStatusView: TextView? = null
    private var syncProgressView: HistorySyncProgressView? = null
    private var headerDownloadStatus: HistoryDownloadHeaderView? = null
    private var headerDownloadGeneration: Int? = null
    private var headerDownloadAttempt = 0
    private var automaticHistoricalSyncActive = false
    private var manualHistoricalSyncActive = false

    private var pollInFlight = false
    private var readingDashboard = false
    private var pendingDashboard: ((CirqaDashboardReader.Summary) -> Unit)? = null

    private fun readDashboard(includeTotals: Boolean = false, show: (CirqaDashboardReader.Summary) -> Unit) {
        if (dashboardWorker.isShutdown) return
        if (!includeTotals && readingDashboard) {
            pendingDashboard = show
            return
        }
        if (!includeTotals) readingDashboard = true
        dashboardWorker.execute {
            val summary = try { CirqaDashboardReader(applicationContext).read(includeTotals = includeTotals) }
                catch (_: android.database.sqlite.SQLiteException) { null }
            handler.post {
                if (!includeTotals) readingDashboard = false
                if (!isFinishing && !isDestroyed) {
                    if (summary != null) show(summary)
                    if (!includeTotals) {
                        val pending = pendingDashboard
                        pendingDashboard = null
                        if (pending != null) readDashboard(show = pending)
                    }
                }
            }
        }
    }

    private val dashboardPoll = object : Runnable {
        override fun run() {
            if (!dashboardPolling || destroyed) return
            connectionIndicatorRefresh?.invoke()
            recorderRefresh?.invoke()
            if ((dashboardVisible || historyVisible) && !pollInFlight) {
                pollInFlight = true
                dashboardWorker.execute {
                    val latest = try { pollDatabase.latestEventId() }
                        catch (_: android.database.sqlite.SQLiteException) { null }
                    handler.post {
                        pollInFlight = false
                        if (dashboardPolling && !destroyed && latest != null) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            // Live data arrives about every second: rebuilding every second kept the screen busy (battery,
                            // TalkBack focus, uiautomator never idle). New data refreshes after a short minimum interval.
                            if (dashboardVisible && LiveRefreshPolicy.due(latest != dashboardLastEventId,
                                    now - dashboardLastRefreshAt, LiveRefreshPolicy.DASHBOARD_MIN_MS)) {
                                dashboardLastEventId = latest
                                dashboardLastRefreshAt = now
                                dashboardRefresh?.invoke()
                            }
                            if (historyVisible && LiveRefreshPolicy.due(latest != historyLastEventId,
                                    now - historyLastRefreshAt, LiveRefreshPolicy.HISTORY_MIN_MS)) {
                                historyLastEventId = latest
                                historyLastRefreshAt = now
                                historyRefresh?.invoke(); refreshDailyFreshness?.invoke()
                            }
                        }
                    }
                }
            }
            if (dashboardPolling && !destroyed) handler.postDelayed(this, 1000L)
        }
    }
    private fun startDashboardPolling() {
        if (dashboardPolling) return
        dashboardPolling = true
        dashboardLastEventId = -1L
        dashboardLastRefreshAt = 0L
        handler.post(dashboardPoll)
    }
    private fun stopDashboardPolling() {
        dashboardPolling = false
        handler.removeCallbacks(dashboardPoll)
    }
    /**
     * Recover archived FIT originals, backfill verified files, and re-index
     * unknown fields on app entry (#149/#150/#204/#637). Work is bounded,
     * idempotent, off the UI thread, and never communicates with the device.
     */
    private fun scheduleUnknownFitInventoryScan() {
        // Never on the tile/dialog worker (they waited minutes behind this scan on the S10), and at most one per process.
        DashboardWorkerWatch.runMaintenanceOnce {
            try {
                val fitRoot = java.io.File(applicationContext.filesDir, "verified_fit")
                CirqaDatabase(applicationContext).use { database ->
                    val storeFields = FitStorageSettings.keepFields(applicationContext) // #812
                    database.storeFitParserFields = storeFields
                    database.archiveExistingDownloads()
                    database.recoverArchivedFitSources(fitRoot) {
                        Thread.currentThread().isInterrupted
                    }
                    CirqaFitBackfill(fitRoot, database, auditDb = database.writableDatabase, storeFields = storeFields).run {
                        Thread.currentThread().isInterrupted
                    }
                    // #144: superseded decoder generations go after every backfill/redecode; compact only when the
                    // recorder is not writing (VACUUM blocks writers) and something was removed.
                    // #144: legacy store only after a verified copy; the renamed file stays 30 days
                    try { database.retireLegacyStoreIfVerified() } catch (_: Exception) {}
                    LegacyStoreRetirement.purgeExpired(applicationContext, System.currentTimeMillis())
                    // #859: also advance historical backfill on app entry when
                    // no new FIT import is available. The maintenance worker
                    // holds a restore-quiescence lease; each day commits separately.
                    try {
                        val zone = java.time.ZoneId.systemDefault()
                        FineObservationRollups.refreshRecent(database.writableDatabase, zone, System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext))
                        AggregationMaintenance.runHistoricalPass(applicationContext, database.writableDatabase, zone) {
                            Thread.currentThread().isInterrupted
                        }
                        FineObservationRollups.pruneExpired(database.writableDatabase, System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext).tiers)
                    } catch (_: Exception) {}
                    // #810/#859: maintain coarse rollups. Raw-data retention remains
                    // unscheduled until the issue's separate destructive-change approval.
                    try {
                        val retentionZone = java.time.ZoneId.systemDefault()
                        val retentionNow = System.currentTimeMillis()
                        val aggregationSettings = AggregationPreferences.read(applicationContext)
                        ObservationRollups.update(database.writableDatabase, retentionZone, retentionNow,
                            aggregationSettings.enabledCoarseHours(), aggregationSettings.coarseKeepMs()) {
                            Thread.currentThread().isInterrupted
                        }
                        // #810 legacy path remains fail-closed for unclassified raw rows.
                        val thinned = ObservationRollups.thin(database.writableDatabase, java.time.ZoneId.systemDefault(),
                            System.currentTimeMillis(), RollupRetentionSettings.retention(applicationContext))
                        ObservationRollups.pruneExpired(database.writableDatabase, System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext))
                        if (thinned > 0) getSharedPreferences("storage_maintenance", MODE_PRIVATE).edit().putBoolean("vacuum_pending", true).apply()
                    } catch (_: Exception) {}
                    // #810 L1 (owner 30.11.): live rollups incl. 5-min HRV from RR – additive, nothing deleted
                    try {
                        UnifiedMeasurements(database.writableDatabase).refresh()
                        val zone = java.time.ZoneId.systemDefault()
                        val now = System.currentTimeMillis()
                        FineObservationRollups.refreshRecent(database.writableDatabase, zone, now,
                            AggregationPreferences.read(applicationContext), live = true)
                        AggregationMaintenance.runHistoricalPass(applicationContext, database.writableDatabase, zone, now, live = true) {
                            Thread.currentThread().isInterrupted
                        }
                        FineObservationRollups.pruneExpired(database.writableDatabase, now,
                            AggregationPreferences.read(applicationContext).tiers, live = true)
                        LiveRollups.update(database.writableDatabase, java.time.ZoneId.systemDefault(), System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext).enabledCoarseHours(),
                            AggregationPreferences.read(applicationContext).coarseKeepMs()) {
                            Thread.currentThread().isInterrupted
                        }
                        // #810 L3: old live readings only with a configured retention (default: keep everything)
                        val liveThinned = LiveRollups.thin(database.writableDatabase, java.time.ZoneId.systemDefault(),
                            System.currentTimeMillis(), RollupRetentionSettings.retention(applicationContext))
                        ObservationRollups.pruneExpired(database.writableDatabase, System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext), live = true)
                        if (liveThinned > 0) getSharedPreferences("storage_maintenance", MODE_PRIVATE).edit().putBoolean("vacuum_pending", true).apply()
                    } catch (_: Exception) {}
                    // #810 (owner 30.11.): connection diagnostics only for the configured time (default 7 days)
                    try {
                        DiagnosticEventRetention.apply(database.writableDatabase, DiagnosticEventRetention.days(applicationContext), System.currentTimeMillis())
                    } catch (_: Exception) {}
                    val removed = database.pruneSupersededFitGenerations() +
                        (if (FitStorageSettings.applyAutomatic(applicationContext, database)) 1 else 0) // owner 29.11.: FIT storage choice
                    if (removed > 0) {
                        getSharedPreferences("storage_maintenance", MODE_PRIVATE).edit().putBoolean("vacuum_pending", true).apply()
                    }
                    val recording = RecorderStatus.isRunning(getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE))
                    val maintenance = getSharedPreferences("storage_maintenance", MODE_PRIVATE)
                    if (!recording && maintenance.getBoolean("vacuum_pending", false)) {
                        database.compact()
                        maintenance.edit().putBoolean("vacuum_pending", false).apply()
                    }
                    CirqaUnknownFitInventory.scanAndPersist(
                        root = fitRoot,
                        store = database,
                        validatedAtEpochMillis = System.currentTimeMillis(),
                        cancelled = { Thread.currentThread().isInterrupted }
                    )
                }
            } catch (_: Exception) {
                // Best-effort and repeatable; retry on a later app entry without logging data.
            }
        }
    }
    override fun onResume() {
        super.onResume()
        activityInForeground = true
        startDashboardPolling()
        connectionIndicatorRefresh?.invoke()
        syncPositionTrackWithBand(); maybeAskBackgroundLocation()
        if (::adapter.isInitialized && ::status.isInitialized && !adapter.isEnabled) {
            status.text = getString(R.string.main_bt_off)
        }
        if (HistoricalSyncPolicy.AUTOMATIC_SYNC_ENABLED) {
            maybeStartAutomaticHistoricalSync()
        }
        applyConnectionMode(true)
    }
    override fun onPause() {
        stopDashboardPolling()
        activityInForeground = false
        applyConnectionMode(false)
        super.onPause()
    }

    private fun applyConnectionMode(appVisible: Boolean) {
        if (!::adapter.isInitialized || destroyed) return
        val prefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false)) return
        val fullRecording = prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) &&
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false) &&
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, false) &&
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_VISIBLE_REALTIME, false)
        if (fullRecording) return
        val action = when (BackgroundActivityDetection.mode(
            appVisible, selectedMainTab == 0, BackgroundActivityDetection.isEnabled(this), fullRecording
        )) {
            BackgroundActivityDetection.Mode.FULL_RECORDING -> return
            BackgroundActivityDetection.Mode.VISIBLE_REALTIME -> CirqaContinuousRecordingService.ACTION_VISIBLE_REALTIME
            BackgroundActivityDetection.Mode.ACTIVITY_WATCH -> CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH
            BackgroundActivityDetection.Mode.STOPPED -> CirqaContinuousRecordingService.ACTION_STOP
        }
        if (action == CirqaContinuousRecordingService.ACTION_STOP) {
            if (AutoStartRecording.isServiceAlive(this)) {
                try { startService(Intent(this, CirqaContinuousRecordingService::class.java).setAction(action)) }
                catch (_: Exception) { }
            }
            return
        }
        if (ActivityCompat.checkSelfPermission(this, permissions().last()) != PackageManager.PERMISSION_GRANTED ||
            !adapter.isEnabled) return
        try {
            val serviceIntent = Intent(this, CirqaContinuousRecordingService::class.java).setAction(action)
            if (AutoStartRecording.isServiceAlive(this)) {
                startService(serviceIntent)
            } else if (appVisible) {
                androidx.core.content.ContextCompat.startForegroundService(this, serviceIntent)
            }
        } catch (_: Exception) {
            // Permission and Bluetooth remain user-controlled; a later resume retries.
        }
    }

    private lateinit var adapter: BluetoothAdapter
    private lateinit var status: TextView
    private lateinit var output: TextView
    private lateinit var devices: LinearLayout
    private lateinit var cirqaCard: TextView
    private lateinit var cirqaEvidenceView: TextView
    private val cirqaScanEvidence = CirqaScanEvidence()
    private val passiveRssiTracker = PassiveRssiTracker()
    private var scanning = false
    private var scanGeneration = 0
    private var destroyed = false
    private var sessionState = BleSessionState.IDLE
    private fun applyEvent(event: BleEvent) {
        sessionState = transition(sessionState, event)
        status.text = "Bluetooth: ${sessionState.name}"
    }
    private val found = mutableSetOf<String>()
    private val deviceRows = mutableMapOf<String, TextView>()
    private val diagnosticRows = mutableMapOf<String, String>()
    private var cirqaBondAddress: String? = null
    private var cirqaScanMatch = false
    private var cirqaGattState = ""
    private val cirqaConnectionHistory = CirqaConnectionHistory()

    /** The layout decides "narrow" once while it is built; see [onConfigurationChanged]. */
    private var bui…20637 tokens truncated… if (missing.isEmpty()) return
        val preferences = getSharedPreferences("bluetooth_permission", MODE_PRIVATE)
        if (!BluetoothPermissionPromptPolicy.shouldPromptOnLaunch(
                preferences.getBoolean("initial_prompt_shown", false), missing.size)) return
        preferences.edit().putBoolean("initial_prompt_shown", true).apply()
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), 10)
    }

    private fun ensureBluetoothEnabled(): Boolean {
        if (adapter.isEnabled) return true
        val message = getString(R.string.main_bt_off_msg)
        status.text = message
        if (::output.isInitialized) output.text = message
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.main_bt_off_title)
            .setMessage(message)
            .setNegativeButton(R.string.main_later, null)
            .setPositiveButton(R.string.main_bt_enable) { _, _ ->
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(this, R.string.main_bt_enable_toast, Toast.LENGTH_LONG).show()
                }
            }
            .show()
        return false
    }

    /**
     * #142/#159: one bounded, read-only metadata query per visit to the device tab. GATT battery
     * and device information are read first; the Garmin `GDIDeviceStatus` query runs only as a
     * fallback. Every observed value is persisted with its source and timestamp. No device writes
     * beyond the approved status query, no pairing, reset, or CLOSE_ALL.
     */
    private fun maybeProbeDeviceMetadata() {
        val now = System.currentTimeMillis()
        if (now - lastDeviceMetadataVisitAt < 10_000L) return // ignore rapid tab re-taps
        lastDeviceMetadataVisitAt = now
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED) return
        if (!::adapter.isInitialized || !adapter.isEnabled) return
        // Never a second GATT client while a history download or the recorder owns the band (it would disturb that run).
        if (!DeviceMetadataStartPolicy.mayStart(CirqaBleSessionGate.isBusy(),
                automaticHistoricalSyncActive || manualHistoricalSyncActive)) return
        deviceMetadataProbe?.close()
        val probe = DeviceMetadataProbe(applicationContext, adapter)
        deviceMetadataProbe = probe
        probe.start { result ->
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                deviceMetadataProbe = null
                if (result.values.isNotEmpty()) {
                    dashboardWorker.execute {
                        try { pollDatabase.storeLiveDeviceMetadata(result.values) } catch (_: Exception) {}
                        runOnUiThread {
                            if (destroyed) return@runOnUiThread
                            deviceStatsLoadedAt = 0L // force the next refresh to reload from the store
                            connectionIndicatorRefresh?.invoke()
                        }
                    }
                }
                if (::status.isInitialized) status.text = result.summary
            }
        }
    }

    private fun ensurePermissions(): Boolean {
        val missing = permissions().filter { ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            status.text = getString(R.string.main_perm_needed)
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 10)
            return false
        }
        return ensureBluetoothEnabled()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 13) {
            // #788: coarse-only ("ungefähr") is accepted as well; the track then holds coarse positions.
            val any = grantResults.any { it == PackageManager.PERMISSION_GRANTED }
            if (any) { syncPositionTrackWithBand(); maybeAskBackgroundLocation() }
            else if (!any) android.widget.Toast.makeText(this, getString(R.string.pos_permission_denied), android.widget.Toast.LENGTH_LONG).show()
        }
        if (requestCode == 14 && grantResults.none { it == PackageManager.PERMISSION_GRANTED } &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            // Android stopped showing the prompt: the choice is only possible on the app's permission page
            try {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", packageName, null)))
                android.widget.Toast.makeText(this, getString(R.string.pos_bg_settings_toast), android.widget.Toast.LENGTH_LONG).show()
            } catch (_: Exception) {}
        }
        if (requestCode == 11) {
            val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (!granted && ::output.isInitialized) {
                output.text = getString(R.string.main_notif_off)
            }
        }
        if (requestCode == 10 && ::status.isInitialized) {
            val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            status.text = getString(if (granted) R.string.main_perm_granted else R.string.main_perm_denied)
            connectionIndicatorRefresh?.invoke()
        }
        if (requestCode == 12 && ::status.isInitialized) {
            val granted = grantResults.isNotEmpty() && grantResults.all {
                it == PackageManager.PERMISSION_GRANTED
            }
            status.text = getString(if (granted) R.string.main_sync_perm_granted else R.string.main_sync_perm_denied)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        if (!ensurePermissions()) return
        if (!adapter.isEnabled) { status.text = getString(R.string.main_bt_off_msg); return }
        if (scanning) return
        val scanner = adapter.bluetoothLeScanner ?: run { status.text = "BLE-Scanner nicht verfügbar"; return }
        devices.removeAllViews(); found.clear(); deviceRows.clear(); diagnosticRows.clear()
        cirqaScanEvidence.reset()
        passiveRssiTracker.reset()
        cirqaEvidenceView.text = cirqaScanEvidence.summary()
        cirqaScanMatch = false
        refreshCirqaCard()
        try {
            scanner.startScan(callback)
        } catch (_: SecurityException) {
            status.text = "Bluetooth-Berechtigung fehlt"; return
        } catch (_: IllegalStateException) {
            status.text = "Bluetooth-Scanner momentan nicht bereit"; return
        }
        scanning = true
        val generation = ++scanGeneration
        applyEvent(BleEvent.START_SCAN)
        status.text = getString(R.string.main_scan_running)
        handler.postDelayed({ if (generation == scanGeneration && !destroyed) stopScan() }, BleSafetyPolicy.scanDurationMillis)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        try { adapter.bluetoothLeScanner?.stopScan(callback) }
        catch (_: SecurityException) { /* Permissions may have been revoked mid-scan. */ }
        catch (_: IllegalStateException) { /* Bluetooth may have been switched off. */ }
        scanning = false
        scanGeneration++
        applyEvent(BleEvent.STOP_SCAN)
        status.text = getString(R.string.main_scan_finished, found.size)
        refreshCirqaCard()
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            runOnUiThread { if (scanning && !destroyed) showDevice(result) }
        }
        override fun onScanFailed(errorCode: Int) {
            val failedCallback: ScanCallback = this
            runOnUiThread {
                if (!destroyed) {
                    // Best-effort cleanup; preserve the failure state and message.
                    if (scanning) {
                        try { adapter.bluetoothLeScanner?.stopScan(failedCallback) }
                        catch (_: SecurityException) { /* Permission revoked. */ }
                        catch (_: IllegalStateException) { /* Bluetooth switched off. */ }
                    }
                    scanning = false
                    scanGeneration++
                    applyEvent(BleEvent.FAILED)
                    status.text = getString(R.string.main_scan_failed, errorCode)
                }
            }
        }
    }

    /** Observes Android's system GATT state for display and diagnostics. */
    @SuppressLint("MissingPermission")
    private fun refreshCirqaCard(): CirqaConnectionHistory.State {
        val permissionGranted = Build.VERSION.SDK_INT < 31 ||
            ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        cirqaBondAddress = null
        val state = if (!permissionGranted) {
            CirqaConnectionHistory.State.PERMISSION_DENIED
        } else try {
            val matched = adapter.bondedDevices.orEmpty().firstOrNull {
                it.name?.contains("CIRQA", ignoreCase = true) == true
            }
            cirqaBondAddress = matched?.address
            when {
                matched == null -> CirqaConnectionHistory.State.NOT_PAIRED
                !adapter.isEnabled -> CirqaConnectionHistory.State.DISCONNECTED
                else -> {
                    val manager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
                    CirqaStateMapping.fromAndroidState(manager.getConnectionState(matched, BluetoothProfile.GATT))
                }
            }
        } catch (_: SecurityException) {
            cirqaBondAddress = null
            CirqaConnectionHistory.State.PERMISSION_DENIED
        } catch (_: IllegalArgumentException) {
            CirqaConnectionHistory.State.UNKNOWN
        }
        cirqaGattState = CirqaStateMapping.label(Strings.of(this), state)
        val prefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        val link = CirqaLinkStatus.evaluate(
            Strings.of(this), RecorderStatus.isRunning(prefs), state,
            prefs.getLong(CirqaContinuousRecordingService.KEY_LAST_READING_MS, -1L).takeIf { it >= 0 },
            System.currentTimeMillis()
        )
        cirqaLink = link
        cirqaConnectionHistory.observe(System.currentTimeMillis(), state)
        val message = buildString {
            appendLine("CIRQA Smart Band")
            if (cirqaBondAddress != null) {
                appendLine(getString(R.string.main_card_bonded))
                if (cirqaScanMatch) appendLine(getString(R.string.main_card_scan_match))
            }
            appendLine(cirqaGattState)
            append(link.label)
        }
        if (cirqaCard.text.toString() != message) cirqaCard.text = message
        return state
    }



    /** Weight quick edit (#118): tap on the weight value; − / + change in 0.1 kg steps, cancel changes nothing. */
    private fun showQuickWeight(onSaved: () -> Unit) {
        val p = getSharedPreferences(SpO2DisplaySettings.STORE, MODE_PRIVATE)
        val d = resources.displayMetrics.density
        val palette = AppPalette.of(this)
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            gravity = android.view.Gravity.CENTER
            textSize = 26f
            setText(p.getString("weight_kg", "").orEmpty().replace('.', ','))
            setSelectAllOnFocus(true)
            hint = "kg"
            contentDescription = getString(R.string.main_weight_input_cd)
        }
        fun stepButton(label: String, delta: Double, description: String) = TextView(this).apply {
            text = label; textSize = 26f; gravity = android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            background = GradientDrawable().apply { setColor(DesignTokens.BRAND_PURPLE); cornerRadius = 14 * d }
            contentDescription = description
            isClickable = true; isFocusable = true
            setOnClickListener { input.setText(WeightStepper.format(WeightStepper.step(input.text.toString(), delta), resources.configuration.locales[0])); input.setSelection(input.text.length) }
            // press-and-hold repeats the step
            val repeat = object : Runnable {
                override fun run() { performClick(); postDelayed(this, 120L) }
            }
            setOnLongClickListener { post(repeat); true }
            setOnTouchListener { v, e ->
                if (e.actionMasked == android.view.MotionEvent.ACTION_UP || e.actionMasked == android.view.MotionEvent.ACTION_CANCEL) v.removeCallbacks(repeat)
                false
            }
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        row.addView(stepButton("−", -WeightStepper.STEP_KG, getString(R.string.main_weight_minus_cd)).apply { tag = "weight_minus" },
            LinearLayout.LayoutParams((56 * d).toInt(), (56 * d).toInt()))
        row.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = (8 * d).toInt(); marginEnd = (8 * d).toInt() })
        row.addView(stepButton("+", WeightStepper.STEP_KG, getString(R.string.main_weight_plus_cd)).apply { tag = "weight_plus" },
            LinearLayout.LayoutParams((56 * d).toInt(), (56 * d).toInt()))
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0)
            addView(row, LinearLayout.LayoutParams(-1, -2))
            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.main_weight_step); textSize = 12f; setTextColor(palette.muted)
                gravity = android.view.Gravity.CENTER; setPadding(0, (8 * d).toInt(), 0, 0)
            })
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.main_weight_title)
            .setView(box)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = WeightStepper.parse(input.text.toString())
                if (value == null || value !in WeightStepper.MIN_KG..WeightStepper.MAX_KG) {
                    Toast.makeText(this, R.string.main_weight_invalid, Toast.LENGTH_LONG).show()
                } else {
                    // stored with one decimal and a dot, like the settings field
                    p.edit().putString("weight_kg", String.format(java.util.Locale.ROOT, "%.1f", value).removeSuffix(".0")).apply()
                    onSaved()
                    dialog.dismiss()
                }
            }
            input.requestFocus()
        }
        DialogProbe.track(dialog).show()
    }

    private fun showBmiInfo(bmi: Bmi.Assessment) {
        val text = buildString {
            append(getString(R.string.bmi_info_body))
            bmi.note?.let { append("\n\n").append(getString(R.string.bmi_info_note, DomainText.tr(this@MainActivity, it))) }
        }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.bmi_info_title).setMessage(text)
            .setPositiveButton(R.string.action_close, null).show()
    }

    override fun onDestroy() {
        // #803/9: removeCallbacksAndMessages below drops a pending short retry; the paused recording must not stay off
        if (pausedRetryPending) { pausedRetryPending = false; try { restartRecordingAfterSync() } catch (_: Exception) {} }
        dashboardWorker.shutdownNow()
        stopDashboardPolling()
        runCatching { pollDatabase.close() }
        dashboardRefresh = null
        connectionIndicatorRefresh = null
        destroyed = true
        headerDownloadStatus?.show(HistorySyncProgress.IDLE)
        headerDownloadStatus = null
        headerDownloadGeneration = null
        handler.removeCallbacksAndMessages(null)
        stopScan()
        // End a running download through its regular terminal path: report "incomplete", release the partial file,
        // close GATT; recordHistoricalSyncResult still persists the report although this screen is gone.
        historicalDownloadProbe?.abort("Download abgebrochen: Ansicht geschlossen.") // German diagnostic report, like all sync reports
        historicalDownloadProbe = null
        deviceMetadataProbe?.close()
        deviceMetadataProbe = null
        super.onDestroy()
    }
    @SuppressLint("MissingPermission")
    private fun showDevice(result: ScanResult) {
        val device = result.device
        val address = device.address
        if (CirqaAddressMatch.matches(cirqaBondAddress, address)) {
            cirqaScanMatch = true
            refreshCirqaCard()
        }
        val record = result.scanRecord
        val label = try { device.name } catch (_: SecurityException) { null }
        val companyIds = mutableListOf<Int>()
        record?.manufacturerSpecificData?.let { data ->
            for (index in 0 until data.size()) companyIds.add(data.keyAt(index))
        }
        val services = record?.serviceUuids?.map { it.uuid.toString() } ?: emptyList()
        val serviceData = record?.serviceData?.entries?.joinToString("; ") { (uuid, bytes) ->
            "${uuid.uuid}: ${BleSafetyPolicy.safeHex(bytes)}"
        } ?: "keine"
        passiveRssiTracker.observe(address, result.rssi, services)
        cirqaScanEvidence.observeFeatures(address,
            !((label ?: record?.deviceName).isNullOrBlank()), companyIds.isNotEmpty(), services.isNotEmpty())
        cirqaScanEvidence.observe(address, CirqaAddressMatch.matches(cirqaBondAddress, address),
            BleAdvertisementIdentity.isGarminHint(label ?: record?.deviceName, companyIds, services))
        cirqaEvidenceView.text = cirqaScanEvidence.summary()
        val description = BleAdvertisementIdentity.describe(
            label ?: record?.deviceName, companyIds, services, result.rssi
        )
        val isCirqaMatch = CirqaAddressMatch.matches(cirqaBondAddress, address)
        val details = (if (isCirqaMatch) getString(R.string.main_row_match) + "\n" else "") +
            "$description\n" + getString(R.string.main_row_service, serviceData)
        diagnosticRows[address] = details
        val row = deviceRows[address]
        if (row != null) {
            row.text = details
            row.contentDescription = details
            return
        }
        if (!found.add(address)) return
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        val item = TextView(this).apply {
            text = details
            textSize = 14f
            setTextColor(AppPalette.of(this@MainActivity).ink)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(AppPalette.of(this@MainActivity).card)
                cornerRadius = dp(16).toFloat()
            }
            contentDescription = details
            isClickable = false
        }
        deviceRows[address] = item
        devices.addView(item, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }
}

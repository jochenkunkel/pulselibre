package de.pulselibre

import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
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
import de.pulselibre.wearable.android.ble.PassiveBleScanController
import de.pulselibre.wearable.android.ble.ScanState
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.cirqa.CirqaWearableProfile
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableOperationHandle
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.ui.device.CirqaRecorderControlsView
import de.pulselibre.ui.device.CirqaConnectionCardTextBuilder
import de.pulselibre.ui.device.DeviceGroupBuilder
import de.pulselibre.ui.device.DeviceScanRowBuilder
import de.pulselibre.ui.main.BodyProfileCardBuilder
import de.pulselibre.gamification.StreakSummaryView
import de.pulselibre.gamification.ChallengesActivity
import de.pulselibre.gamification.buildGamificationEntryCard
import de.pulselibre.ui.main.BandActivityControlsView
import de.pulselibre.ui.main.DailyHistoryFreshnessViewController
import de.pulselibre.ui.main.UnknownFieldsRefreshController
import de.pulselibre.ui.main.HistoryDownloadHeaderController
import de.pulselibre.ui.main.MainConnectionModePolicy
import de.pulselibre.ui.main.MainConnectionModeController
import de.pulselibre.ui.main.MainActionButtonBuilder
import de.pulselibre.ui.main.MainScreenViewFactory
import de.pulselibre.ui.main.MainHeaderScaffoldBuilder
import de.pulselibre.ui.main.QuickWeightDialogBuilder
import de.pulselibre.ui.main.MainDashboardTeaserBuilder
import de.pulselibre.ui.main.MainHeaderScrollController
import de.pulselibre.ui.main.MainDashboardPollingController
import de.pulselibre.ui.main.MainNavigationView
import de.pulselibre.ui.main.MainTabContentBuilder
import de.pulselibre.ui.main.MainTabController
import de.pulselibre.ui.main.MainHeaderWearStateController
import de.pulselibre.ui.main.MainHeaderStatusViewController
import de.pulselibre.ui.main.HistorySyncStatusViewBuilder
import de.pulselibre.ui.settings.PersonalSettings
import de.pulselibre.positiontracking.PositionTrackFollowAction
import de.pulselibre.positiontracking.PositionTrackFollowPolicy
import de.pulselibre.positiontracking.PositionTracking

class MainActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(AppLanguageSettings.wrap(newBase))
    private val handler = Handler(Looper.getMainLooper())
    private val headerWearStateController = MainHeaderWearStateController()
    internal companion object {
        /** Test seam: lets UI tests inject an isolated gamification controller; production leaves it null. */
        @Volatile internal var streakControllerFactoryForTest: ((android.content.Context) -> de.pulselibre.gamification.GamificationController)? = null

        /** Test seams: capture history retry/owner-timeout schedules so tests need not wait minutes; production null. */
        @Volatile internal var handlerScheduleForTest: ((Long, () -> Unit) -> () -> Unit)? = null
        @Volatile internal var historyRetrySchedulerForTest: ((Long, () -> Unit) -> Unit)? = null
        /** Test seam: isolates Activity behavior tests from background WorkManager/enqueue side effects; production false. */
        @Volatile internal var skipBackgroundMaintenanceForTest: Boolean = false

        /** #875: pause before a failed app-entry maintenance is started again on the next resume. */
        const val MAINTENANCE_RETRY_MS = 5 * 60_000L
        const val RECORDING_PAUSE_TIMEOUT_MS = 20_000L
        const val HISTORY_MAINTENANCE_WAIT_MS = 3 * 60_000L
        const val HISTORY_TRANSPORT_WAIT_TIMEOUT_MS = 2 * 60_000L
        const val PAIRING_TRANSPORT_TIMEOUT_MS = 3 * 60_000L
        const val POST_SYNC_MAINTENANCE_DELAY_MS = 30_000L
        /** #791: one download this long after an activity ended; the band releases the file only then. */
        const val AFTER_ACTIVITY_DOWNLOAD_MS = 3 * 60_000L
        const val RECORDING_SETTLE_MS = 1_500L
        /** Polling can signal new live data frequently; streak card full-history refreshes are coalesced. */
        const val STREAK_SUMMARY_POLL_MIN_MS = 15_000L
    }
    /** One long-lived helper for the 1-second change poll instead of opening/closing the database every second (#114). */
    private val pollDatabase by lazy { CirqaDatabase(applicationContext) }
    private val dashboardPollingReadPort by lazy { DatabaseDashboardPollingReadPort { pollDatabase } }
    private val mainConnectionModeController by lazy(LazyThreadSafetyMode.NONE) {
        MainConnectionModeController(
            chooseAction = { appVisible ->
                if (ExplicitAppExit.isRequested(this) || !::adapter.isInitialized || destroyed) {
                    MainConnectionModePolicy.Action.NONE
                } else {
                    val prefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
                    MainConnectionModePolicy.action(
                        appVisible = appVisible,
                        overviewSelected = selectedMainTab == 0,
                        backgroundDetectionEnabled = BackgroundActivityDetection.isEnabled(this),
                        resumeAfterSync = prefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false),
                        recordingRunning = prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false),
                        stopRequested = prefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false),
                        activityWatchRunning = prefs.getBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, false),
                        visibleRealtimeRunning = prefs.getBoolean(CirqaContinuousRecordingService.KEY_VISIBLE_REALTIME, false),
                        serviceAlive = AutoStartRecording.isServiceAlive(this),
                        storageRecoveryRequired = RecorderStorageRecoveryGate.isRequired(prefs),
                    )
                }
            },
            canConnect = {
                ActivityCompat.checkSelfPermission(this, permissions().last()) == PackageManager.PERMISSION_GRANTED &&
                    adapter.isEnabled
            },
            isServiceAlive = { AutoStartRecording.isServiceAlive(this) },
            stopService = {
                try {
                    startService(Intent(this, CirqaContinuousRecordingService::class.java)
                        .setAction(CirqaContinuousRecordingService.ACTION_STOP))
                } catch (_: Exception) { }
            },
            startService = { action, foreground ->
                try {
                    val serviceAction = when (action) {
                        MainConnectionModePolicy.Action.VISIBLE_REALTIME -> CirqaContinuousRecordingService.ACTION_VISIBLE_REALTIME
                        MainConnectionModePolicy.Action.ACTIVITY_WATCH -> CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH
                        MainConnectionModePolicy.Action.NONE, MainConnectionModePolicy.Action.STOP -> return@MainConnectionModeController
                    }
                    val intent = Intent(this, CirqaContinuousRecordingService::class.java).setAction(serviceAction)
                    if (foreground) androidx.core.content.ContextCompat.startForegroundService(this, intent) else startService(intent)
                } catch (_: Exception) {
                    // Permission and Bluetooth remain user-controlled; a later resume retries.
                }
            },
        )
    }
    private var dashboardRefresh: (() -> Unit)? = null
    private var connectionIndicatorRefresh: (() -> Unit)? = null
    private var cirqaLink = CirqaLinkStatus.Result(CirqaLinkStatus.Kind.UNAVAILABLE, false, "")
    private var historyRefresh: (() -> Unit)? = null
    private var historyLiveRefresh: (() -> Unit)? = null
    private var refreshDailyFreshness: (() -> Unit)? = null
    private var refreshBandActivity: (() -> Unit)? = null
    /** A live end command stays guarded until the band reports a terminal/inactive state. */
    private var endingBandActivity = false
    private var activitiesRefresh: (() -> Unit)? = null
    private var logoRef: PulseLogoView? = null
    private var lastBandActivityRunning = false
    private var headerStatusController: MainHeaderStatusViewController? = null
    /** #801: scrolls the device tab to the band-activity controls (end and save behind a confirmation). */
    private var showActivityControls: (() -> Unit)? = null
    private val historyDownloadHeaderController = HistoryDownloadHeaderController()
    /** #803/9: a short retry holds the recording paused; if the screen dies before it runs, the recording restarts. */
    private var pausedRetryPending = false
    /** #875: when the last maintenance failed, the next onResume after this time starts it again (0 = none due). */
    @Volatile private var maintenanceRetryAtMs = 0L
    /**
     * #1061 (S25 10.12.2026, 08:57 and 16:45): a delayed retry that fired while the app was in the background stopped
     * the recording for the sync, and the restart afterwards never produced a recording session (Android refuses to
     * start the foreground service from the background), so the recording stayed off until the owner restarted it.
     * A retry that comes due in the background therefore waits here and runs on the next [onResume].
     */
    private var deferredRetry: (() -> Unit)? = null
    /** S25 11.12.2026: Android refused the restart after a download that ended in the background; redo it on resume. */
    private var deferredRecordingRestart = false
    private var activitiesRelease: (() -> Unit)? = null
    private var deviceOverviewRef: DeviceOverviewView? = null
    /** Re-reads the profile into the overview card; also needed after saving via the header settings button. */
    private var refreshBodyCardRef: (() -> Unit)? = null
    private var bodyBatteryAvatar: BodyProfileBatteryView? = null
    private var bodyStressLevelBar: StressLevelBarView? = null
    private var bodyEnergyLevelBar: EnergyLevelBarView? = null
    private var streakSummaryView: StreakSummaryView? = null
    private var lastStreakSummaryRefreshAtMs = 0L
    private var deviceStatsLoadedAt = 0L
    /** One bounded, read-only metadata operation at a time (#142/#159/#1184). */
    private var deviceMetadataHandle: WearableOperationHandle? = null
    private lateinit var deviceStatusRefresh: DeviceStatusRefreshController
    private val deviceStatusRefreshTick: Runnable = Runnable {
        if (!destroyed && ::deviceStatusRefresh.isInitialized) deviceStatusRefresh.periodic()
    }
    private var chargingResumeStartedAtMs = 0L
    private val chargingResumeTick: Runnable = Runnable {
        if (destroyed || ExplicitAppExit.isRequested(this)) {
            chargingResumeStartedAtMs = 0L
            return@Runnable
        }
        val blocked = !CirqaBleSessionGate.isAvailable() || automaticHistoricalSyncActive ||
            manualHistoricalSyncActive || liveRecordingHandover != null ||
            RestoreQuiescenceGate.isExclusive() || PendingRestoreRecovery.isRunning
        if (blocked) {
            if (android.os.SystemClock.elapsedRealtime() - chargingResumeStartedAtMs >= RECORDING_PAUSE_TIMEOUT_MS) {
                chargingResumeStartedAtMs = 0L
                syncLog("live resume after charging end deferred: BLE transport stayed busy")
            } else {
                handler.postDelayed(chargingResumeTick, 250L)
            }
            return@Runnable
        }
        chargingResumeStartedAtMs = 0L
        resumeRecordingIfInterrupted()
    }
    private lateinit var mainTabController: MainTabController
    private lateinit var mainHeaderScrollController: MainHeaderScrollController
    private lateinit var mainDashboardPollingController: MainDashboardPollingController
    private var debugDevicesVisible = false
    private var recorderRefresh: (() -> Unit)? = null
    private val dashboardWorker = DashboardWorkerWatch.newDashboardWorker()
    private var historicalDownloadHandle: WearableOperationHandle? = null
    private var pendingHistoryReservation: CirqaBleReservation? = null
    private var historicalSyncStatusView: TextView? = null
    private var syncProgressView: HistorySyncProgressView? = null
    private var headerDownloadStatus: HistoryDownloadHeaderView? = null
    private var automaticHistoricalSyncActive = false
    private var manualHistoricalSyncActive = false
    private var liveFirstState: LiveFirstHistoryStateStore.State? = null
    private val liveFirstStateStore by lazy(LazyThreadSafetyMode.NONE) { LiveFirstHistoryStateStore(applicationContext) }
    private var liveFirstBlockedSinceElapsedMs = 0L
    private var liveRecordingHandover: LiveRecordingHandover? = null
    private val liveFirstHistoryTick = Runnable { maybeStartAutomaticHistoricalSync() }

    private fun readDashboard(includeTotals: Boolean = false, show: (CirqaDashboardReader.Summary) -> Unit) {
        mainDashboardPollingController.readDashboard(includeTotals, show)
    }
    private fun startDashboardPolling() { if (::mainDashboardPollingController.isInitialized) mainDashboardPollingController.start() }
    private fun stopDashboardPolling() { if (::mainDashboardPollingController.isInitialized) mainDashboardPollingController.stop() }
    /**
     * Recover archived FIT originals, backfill verified files, and re-index
     * unknown fields on app entry (#149/#150/#204/#637). Work is bounded,
     * idempotent, off the UI thread, and never communicates with the device.
     */
    private fun scheduleUnknownFitInventoryScan() {
        if (skipBackgroundMaintenanceForTest) return
        // Never on the tile/dialog worker (they waited minutes behind this scan on the S10), and at most one per process.
        // #1032: every step also stops once a restore holds the gate; after an update this re-index ran for minutes
        // and the waiting restore failed with "Wartungsarbeiten haben Schreibvorgänge nicht rechtzeitig beendet".
        DashboardWorkerWatch.runMaintenanceOnce("app-start") {
            AggregationMaintenanceDiagnostics.start(applicationContext)
            // #859: name the failing step; the S10 only showed "FIT-inventory (SQLiteDatabaseLockedException)".
            var stage = "FIT-import"
            var backfillFollowUp = false
            try {
                val fitRoot = java.io.File(applicationContext.filesDir, "verified_fit")
                CirqaDatabase(applicationContext).use { database ->
                    val storeFields = FitStorageSettings.keepFields(applicationContext) // #812
                    database.storeFitParserFields = storeFields
                    stage = "FIT-import"
                    // #875 (S10 10.12.2026 12:07): a concurrent writer made this step fail with
                    // SQLiteDatabaseLockedException and the whole maintenance (incl. the generation-11 re-decode)
                    // stopped for the rest of the process. Both steps are idempotent, so wait patiently.
                    DashboardWorkerWatch.maintenanceStage = "FIT-import/archive"
                    CirqaSqliteBusyRetry.runPatiently { database.archiveExistingDownloads() }
                    DashboardWorkerWatch.maintenanceStage = "FIT-import/recover"
                    CirqaSqliteBusyRetry.runPatiently {
                        database.recoverArchivedFitSources(fitRoot) {
                            Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                        }
                    }
                    DashboardWorkerWatch.maintenanceStage = "FIT-import/backfill"
                    val importQueue = FitImportQueue(fitRoot,
                        java.io.File(applicationContext.filesDir, "fit_import_queue"))
                    val backfill = CirqaFitBackfill(fitRoot, database, auditDb = database.writableDatabase, storeFields = storeFields,
                        currentSources = database.fitSourcesWithActiveGeneration(FitHistoricalObservations.DECODER_VERSION,
                            FitHistoricalObservations.PROFILE_VERSION),
                        importQueue = importQueue).run {
                        Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                    }
                    val currentAfterBackfill = database.fitSourcesWithActiveGeneration(
                        FitHistoricalObservations.DECODER_VERSION,
                        FitHistoricalObservations.PROFILE_VERSION
                    )
                    val remainingJobs = importQueue.reconcile(currentAfterBackfill)
                    val now = System.currentTimeMillis()
                    val importFollowUpDelay = when {
                        backfill.truncated || remainingJobs.any { it.state == FitImportQueue.State.PENDING } ->
                            POST_SYNC_MAINTENANCE_DELAY_MS
                        else -> remainingJobs.filter { it.state == FitImportQueue.State.RETRY }
                            .minOfOrNull { (it.retryAtEpochMillis - now).coerceAtLeast(1_000L) }
                    }
                    if (importFollowUpDelay != null) {
                        FitImportQueueWork.enqueue(applicationContext, importFollowUpDelay)
                    }
                    // #144: superseded decoder generations go after every backfill/redecode; compact only when the
                    // recorder is not writing (VACUUM blocks writers) and something was removed.
                    // #144: legacy store only after a verified copy; the renamed file stays 30 days
                    if (RestoreQuiescenceGate.isExclusive()) return@runMaintenanceOnce // #1065: yield to a waiting restore
                    DashboardWorkerWatch.maintenanceStage = "legacy-store"
                    try { database.retireLegacyStoreIfVerified() } catch (_: Exception) {}
                    LegacyStoreRetirement.purgeExpired(applicationContext, System.currentTimeMillis())
                    if (RestoreQuiescenceGate.isExclusive()) return@runMaintenanceOnce // #1065: yield to a waiting restore
                    // #859: also advance historical backfill on app entry when
                    // no new FIT import is available. The maintenance worker
                    // holds a restore-quiescence lease; each day commits separately.
                    DashboardWorkerWatch.maintenanceStage = "fine-rollups"
                    try {
                        val zone = java.time.ZoneId.systemDefault()
                        FineObservationRollups.refreshRecent(database.writableDatabase, zone, System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext))
                        val fitPass = AggregationMaintenance.runHistoricalPassDetailed(applicationContext, database.writableDatabase, zone) {
                            Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                        }
                        backfillFollowUp = backfillFollowUp || !fitPass.finished
                        FineObservationRollups.pruneExpired(database.writableDatabase, System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext).tiers)
                    } catch (e: Exception) { AggregationMaintenanceDiagnostics.recordFailure(applicationContext, "fine-rollups", e) }
                    if (RestoreQuiescenceGate.isExclusive()) return@runMaintenanceOnce // #1065: yield to a waiting restore
                    // #810/#859: update coarse rollups before the narrowly
                    // proven FIT resting-pulse retention pass.
                    DashboardWorkerWatch.maintenanceStage = "FIT-retention"
                    // #875 (S10 11.12.2026, 10:24 and 20:39): SQLITE_BUSY in every run while a measurement refresh
                    // held its write lock 9–15 s ("FIT-retention [refresh 9s]"). Run exclusive of that refresh; no write
                    // transaction is open here, so taking the lock first keeps the order refresh uses.
                    try { UnifiedMeasurements.exclusiveOfRefresh {
                        val retentionZone = java.time.ZoneId.systemDefault()
                        val retentionNow = System.currentTimeMillis()
                        val aggregationSettings = AggregationPreferences.read(applicationContext)
                        val sleepRowsRemoved = SleepPhaseRetention.apply(database.writableDatabase, retentionZone,
                            retentionNow, aggregationSettings.sleepDays)
                        if (sleepRowsRemoved > 0) SleepStageInvalidation.invalidate()
                        ObservationRollups.update(database.writableDatabase, retentionZone, retentionNow,
                            aggregationSettings.enabledCoarseHours(), aggregationSettings.coarseKeepMs()) {
                            Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                        }
                        // #859: only FIT all-day monitoring rows and dedicated
                        // resting-pulse fields pass exact proof and tombstoning.
                        val retentionBatch = AggregationMaintenance.applySelectiveRetentionBatch(
                            database.writableDatabase,retentionZone,retentionNow,aggregationSettings,
                            protectedIntervals = AggregationMaintenance.protectedLiveActivityIntervals(
                                applicationContext, database.writableDatabase, retentionZone, retentionNow))
                        val retentionReport = retentionBatch.report
                        backfillFollowUp = backfillFollowUp || retentionBatch.pending
                        AggregationMaintenanceDiagnostics.recordSelectiveRetention(applicationContext, retentionReport)
                        // #810 legacy path remains fail-closed for unclassified raw rows.
                        val thinned = ObservationRollups.thin(database.writableDatabase, java.time.ZoneId.systemDefault(),
                            System.currentTimeMillis(), RollupRetentionSettings.retention(applicationContext))
                        ObservationRollups.pruneExpired(database.writableDatabase, System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext))
                        if (thinned > 0 || retentionReport.deleted > 0 || sleepRowsRemoved > 0) getSharedPreferences("storage_maintenance", MODE_PRIVATE).edit().putBoolean("vacuum_pending", true).apply()
                    } } catch (e: Exception) {
                        // #875: SQLITE_BUSY here on every S10 run; name a concurrent measurement refresh if one holds the lock
                        AggregationMaintenanceDiagnostics.recordFailure(applicationContext,
                            AggregationMaintenanceDiagnostics.withConcurrentRefresh("FIT-retention", UnifiedMeasurements.runningRefreshMs()), e)
                    }
                    if (RestoreQuiescenceGate.isExclusive()) return@runMaintenanceOnce // #1065: yield to a waiting restore
                    // #810 L1 (owner 30.11.): live rollups incl. 5-min HRV from RR – additive, nothing deleted
                    DashboardWorkerWatch.maintenanceStage = "Live-rollups"
                    try {
                        UnifiedMeasurements(database.writableDatabase).refresh()
                        val zone = java.time.ZoneId.systemDefault()
                        val now = System.currentTimeMillis()
                        FineObservationRollups.refreshRecent(database.writableDatabase, zone, now,
                            AggregationPreferences.read(applicationContext), live = true)
                        val livePass = AggregationMaintenance.runHistoricalPassDetailed(applicationContext, database.writableDatabase, zone, now, live = true) {
                            Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                        }
                        backfillFollowUp = backfillFollowUp || !livePass.finished
                        FineObservationRollups.pruneExpired(database.writableDatabase, now,
                            AggregationPreferences.read(applicationContext).tiers, live = true)
                        LiveRollups.update(database.writableDatabase, java.time.ZoneId.systemDefault(), System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext).enabledCoarseHours(),
                            AggregationPreferences.read(applicationContext).coarseKeepMs()) {
                            Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                        }
                        // #810 L3: old live readings only with a configured retention (default: keep everything)
                        val liveMaintenanceNow = System.currentTimeMillis()
                        val liveZone = java.time.ZoneId.systemDefault()
                        val liveReport = AggregationMaintenance.applyLiveRetentionWithReport(
                            applicationContext, database.writableDatabase, liveZone, liveMaintenanceNow,
                            AggregationPreferences.read(applicationContext))
                        AggregationMaintenanceDiagnostics.recordLiveRetention(applicationContext, liveReport)
                        ObservationRollups.pruneExpired(database.writableDatabase, System.currentTimeMillis(),
                            AggregationPreferences.read(applicationContext), live = true)
                        if (liveReport.deletedEvents > 0) getSharedPreferences("storage_maintenance", MODE_PRIVATE).edit().putBoolean("vacuum_pending", true).apply()
                    } catch (e: Exception) { AggregationMaintenanceDiagnostics.recordFailure(applicationContext, "Live-rollups", e) }
                    // #810 (owner 30.11.): connection diagnostics only for the configured time (default 7 days)
                    DashboardWorkerWatch.maintenanceStage = "connection-diagnostics"
                    try {
                        DiagnosticEventRetention.apply(database.writableDatabase, DiagnosticEventRetention.days(applicationContext), System.currentTimeMillis())
                    } catch (e: Exception) { AggregationMaintenanceDiagnostics.recordFailure(applicationContext, "connection-diagnostics", e) }
                    if (RestoreQuiescenceGate.isExclusive()) return@runMaintenanceOnce // #1065: yield to a waiting restore
                    stage = "FIT-generations"; DashboardWorkerWatch.maintenanceStage = stage
                    val removed = database.pruneSupersededFitGenerations() +
                        (if (FitStorageSettings.applyAutomatic(applicationContext, database)) 1 else 0) // owner 29.11.: FIT storage choice
                    if (removed > 0) {
                        getSharedPreferences("storage_maintenance", MODE_PRIVATE).edit().putBoolean("vacuum_pending", true).apply()
                    }
                    val recording = RecorderStatus.isRunning(getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE))
                    val maintenance = getSharedPreferences("storage_maintenance", MODE_PRIVATE)
                    if (!recording && maintenance.getBoolean("vacuum_pending", false)) {
                        // VACUUM duplicates the entire DB while rebuilding it; large stores can exhaust native memory.
                        // It is optional cleanup, so drop the request above the strict size budget. Small stores still
                        // wait for other SQLite users and retain the request if they remain busy.
                        val databaseFiles = DatabaseFiles.sizes(applicationContext)
                        if (!StorageCompaction.mayRunAutomaticVacuum(databaseFiles.databaseBytes, databaseFiles.walBytes)) {
                            maintenance.edit().putBoolean("vacuum_pending", false).apply()
                        } else if (StorageCompaction.compactOrDefer { database.compact() }) {
                            maintenance.edit().putBoolean("vacuum_pending", false).apply()
                        }
                    }
                    if (RestoreQuiescenceGate.isExclusive()) return@runMaintenanceOnce // #1065: yield to a waiting restore
                    stage = "FIT-inventory"; DashboardWorkerWatch.maintenanceStage = stage
                    // #875: rotate the bounded re-verification window across app entries (device-local cursor).
                    val inventoryCursor = getSharedPreferences("fit_inventory_scan", MODE_PRIVATE)
                    val (inventoryScan, _) = CirqaUnknownFitInventory.scanAndPersist(
                        root = fitRoot,
                        store = database,
                        validatedAtEpochMillis = System.currentTimeMillis(),
                        cancelled = { Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive() },
                        startAfter = inventoryCursor.getString("last_file", null)
                    )
                    inventoryScan.lastFileName?.let { inventoryCursor.edit().putString("last_file", it).apply() }
                }
            } catch (e: Exception) {
                AggregationMaintenanceDiagnostics.recordFailure(applicationContext, stage, e)
                // Best-effort and repeatable; retry on a later app entry without logging data.
                // #875: the recorder keeps the process alive for days, so "later app entry" must include onResume.
                maintenanceRetryAtMs = System.currentTimeMillis() + MAINTENANCE_RETRY_MS
            } finally {
                AggregationMaintenanceDiagnostics.recordBackfillPending(applicationContext, backfillFollowUp)
                AggregationMaintenanceDiagnostics.finish(applicationContext)
                if (backfillFollowUp) AggregationMaintenanceWork.enqueue(applicationContext, 2_000L)
                de.pulselibre.activities.ActivityMigrationWork.enqueue(applicationContext, 1_000L)
            }
        }
    }

    /** Drain the AP1 journal after BLE transport, without holding the wearable session open. */
    private fun schedulePendingFitImports() {
        if (skipBackgroundMaintenanceForTest) return
        // WorkManager persists this request across Activity destruction and process death.
        // The worker still uses the AP1 journal and the active database generation as truth.
        FitImportQueueWork.enqueue(applicationContext)
    }
    // A restore on the data screen replaces profile, settings and data this screen was built from.
    private val builtForRestoreGeneration = RestoreGeneration.current()

    /** Shown while an interrupted restore is rolled back; the normal screen is built only afterwards. */
    private var restoreNoticeOnly = false

    private fun showRestoreRecoveryNotice() {
        restoreNoticeOnly = true
        val failed = PendingRestoreRecovery.failed
        setContentView(android.widget.TextView(this).apply {
            text = getString(if (failed != null) R.string.restore_recovery_failed else R.string.restore_recovery_running)
            textSize = 18f; gravity = android.view.Gravity.CENTER; setPadding(48, 48, 48, 48)
        })
        if (failed == null) handler.postDelayed({ if (!isFinishing) recreate() }, 1_000L)
    }

    private fun requestStreakSummaryRefresh(force: Boolean) {
        val view = streakSummaryView ?: return
        if (!view.tabShown || view.windowVisibility != android.view.View.VISIBLE) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastStreakSummaryRefreshAtMs < STREAK_SUMMARY_POLL_MIN_MS) return
        lastStreakSummaryRefreshAtMs = now
        view.refresh()
    }

    override fun onResume() {
        super.onResume()
        if (::adapter.isInitialized) refreshCirqaCard()
        if (restoreNoticeOnly) return
        if (ExplicitAppExit.isRequested(this)) { finishAffinity(); return }
        if (RestoreGeneration.changedSince(builtForRestoreGeneration)) { recreate(); return }
        // A newly saved local avatar must appear immediately when returning from the editor.
        bodyBatteryAvatar?.avatar?.reloadAvatar()
        requestStreakSummaryRefresh(force = true)
        activityInForeground = true
        if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.foreground()
        if (maintenanceRetryAtMs in 1..System.currentTimeMillis()) {
            maintenanceRetryAtMs = 0L
            scheduleUnknownFitInventoryScan()
        }
        startDashboardPolling()
        connectionIndicatorRefresh?.invoke()
        syncPositionTrackWithBand(); maybeAskBackgroundLocation()
        if (::adapter.isInitialized && ::status.isInitialized && !adapter.isEnabled) {
            status.text = getString(R.string.main_bt_off)
        }
        deferredRetry?.let { retry ->
            deferredRetry = null
            syncLog("retry resumed: app in foreground")
            retry()
        }
        val restartAfterHistoryPending = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
            .getBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, false)
        if (deferredRecordingRestart || restartAfterHistoryPending) {
            deferredRecordingRestart = false
            RecordingPausedNotice.cancel(this)
            syncLog("restart recording resumed: app in foreground")
            resumeRecordingAfterHistoryTransport(recordingWasPaused = true)
            // This persistent handover owns the BLE restart. Do not let the generic mode controller race it.
            handler.removeCallbacks(liveFirstHistoryTick)
            return
        }
        // #1049: a full START was just sent; the mode controller would read the stale flags and override it.
        val recordingResumeRequested = resumeRecordingIfInterrupted()
        if (!recordingResumeRequested) applyConnectionMode(true)
        // Live is requested first on every foreground entry/reconnect. Automatic history is
        // scheduled only after that request, and waits for a real sample or a bounded timeout.
        if (HistoricalSyncPolicy.AUTOMATIC_SYNC_ENABLED) maybeStartAutomaticHistoricalSync(verifyBondedTarget = true)
    }

    override fun onPause() {
        if (restoreNoticeOnly) { super.onPause(); return } // the normal screen was never built
        handler.removeCallbacks(liveFirstHistoryTick)
        stopDashboardPolling()
        activityInForeground = false
        if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.stopped()
        deviceMetadataHandle?.cancel("Activity paused")
        deviceMetadataHandle = null
        applyConnectionMode(false)
        super.onPause()
    }

    private fun applyConnectionMode(appVisible: Boolean) {
        if (ExplicitAppExit.isRequested(this)) return
        mainConnectionModeController.apply(appVisible)
    }

    private lateinit var adapter: BluetoothAdapter
    private lateinit var passiveScanController: PassiveBleScanController
    private val scanning: Boolean
        get() = ::passiveScanController.isInitialized && passiveScanController.isScanning
    private lateinit var status: TextView
    private lateinit var output: TextView
    private lateinit var devices: LinearLayout
    private lateinit var cirqaCard: TextView
    private lateinit var cirqaEvidenceView: TextView
    private val cirqaScanEvidence = CirqaScanEvidence()
    private val passiveRssiTracker = PassiveRssiTracker()
    private var destroyed = false
    private val found = mutableSetOf<String>()
    private val pairingCandidates = mutableSetOf<String>()
    private val deviceRows = mutableMapOf<String, TextView>()
    private val diagnosticRows = mutableMapOf<String, String>()
    private var cirqaBondAddress: String? = null
    private var pairingTargetAddress: String? = null
    private var pairingTransportOwner: Any? = null
    private var pairingTransportTimeout: Runnable? = null
    private var cirqaPairingPhase = CirqaPairingFlow.Phase.INSTRUCTIONS
    private val bondStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            if (Build.VERSION.SDK_INT >= 31 && ActivityCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.BLUETOOTH_CONNECT
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                releasePairingTransportOwner()
                pairingTargetAddress = null
                cirqaPairingPhase = CirqaPairingFlow.Phase.PERMISSION_REQUIRED
                Toast.makeText(this@MainActivity, R.string.dev_pair_permission, Toast.LENGTH_LONG).show()
                return
            }
            val device = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            if (device == null || !CirqaAddressMatch.matches(pairingTargetAddress, device.address)) return
            cirqaPairingPhase = when (device.bondState) {
                BluetoothDevice.BOND_BONDED -> CirqaPairingFlow.bondChanged(CirqaPairingFlow.BondState.BONDED)
                BluetoothDevice.BOND_BONDING -> CirqaPairingFlow.bondChanged(CirqaPairingFlow.BondState.BONDING)
                else -> CirqaPairingFlow.bondChanged(CirqaPairingFlow.BondState.NONE)
            }
            if (device.bondState != BluetoothDevice.BOND_BONDING) releasePairingTransportOwner()
            if (cirqaPairingPhase == CirqaPairingFlow.Phase.CANCELLED) pairingTargetAddress = null
            refreshCirqaCard()
            if (activityInForeground) maybeStartAutomaticHistoricalSync(verifyBondedTarget = true)
            // Let the Android stack settle the fresh bond before the first GATT connection.
            if (CirqaPairingFlow.shouldVerify(cirqaPairingPhase)) status.postDelayed({ verifyGarminProtocol() }, 1500L)
        }
    }
    private val bluetoothStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> if (activityInForeground) {
                    if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.reconnect()
                    if (cirqaPairingPhase == CirqaPairingFlow.Phase.VERIFY_BUSY) verifyGarminProtocol()
                    val restartPending = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
                        .getBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, false)
                    if (restartPending) resumeRecordingAfterHistoryTransport(recordingWasPaused = true)
                    else {
                        applyConnectionMode(true)
                        maybeStartAutomaticHistoricalSync(verifyBondedTarget = true)
                    }
                }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    if (pairingTransportOwner != null) {
                        releasePairingTransportOwner()
                        pairingTargetAddress = null
                        if (!cirqaPairingPhase.androidBondEstablished) cirqaPairingPhase = CirqaPairingFlow.Phase.CANCELLED
                    }
                    if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.stopped()
                    handler.removeCallbacks(liveFirstHistoryTick)
                    chargingResumeStartedAtMs = 0L
                    handler.removeCallbacks(chargingResumeTick)
                    if (liveFirstState != null) historicalSyncStatusView?.setText(R.string.main_live_first_bt_off)
                }
            }
        }
    }
    private var pairingVerification: de.pulselibre.wearable.cirqa.android.ble.CirqaSettingsGattSession? = null
    private var pairingVerificationPending = false

    /** #1167: read-only proof that the bonded band answers PulseLibre in the Garmin protocol. */
    @SuppressLint("MissingPermission")
    private fun verifyGarminProtocol() {
        if (pairingVerification != null ||
            (!CirqaPairingFlow.shouldVerify(cirqaPairingPhase) && cirqaPairingPhase != CirqaPairingFlow.Phase.VERIFY_BUSY)) return
        if (!CirqaBleSessionGate.isAvailable()) {
            if (pairingVerificationPending) return
            pairingVerificationPending = true
            CirqaBleSessionGate.whenAvailable {
                handler.post {
                    pairingVerificationPending = false
                    if (!destroyed && !ExplicitAppExit.isRequested(this) &&
                        (CirqaPairingFlow.shouldVerify(cirqaPairingPhase) ||
                            cirqaPairingPhase == CirqaPairingFlow.Phase.VERIFY_BUSY)) verifyGarminProtocol()
                }
            }
            return
        }
        val device = try {
            adapter.bondedDevices.orEmpty().firstOrNull { it.name?.contains("CIRQA", true) == true }
        } catch (_: SecurityException) { null } ?: return
        cirqaPairingPhase = CirqaPairingFlow.Phase.VERIFYING
        refreshCirqaCard()
        val session = de.pulselibre.wearable.cirqa.android.ble.CirqaSettingsGattSession(
            this, device,
            object : de.pulselibre.wearable.cirqa.android.ble.CirqaMetadataSessionOwnership {
                override fun acquire(candidate: Any): Boolean = CirqaBleSessionGate.acquire(
                    candidate, de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.PAIRING,
                )
                override fun release(candidate: Any) = CirqaBleSessionGate.release(candidate)
            },
            object : de.pulselibre.wearable.cirqa.android.ble.CirqaMetadataDiagnostics {
                override fun record(kind: de.pulselibre.wearable.cirqa.android.ble.CirqaMetadataDiagnosticKind, size: Int, status: Int?, channel: Int?) = Unit
            },
        )
        pairingVerification = session
        session.start(java.util.Locale.getDefault().toLanguageTag().replace('-', '_'), null) { result ->
            if (pairingVerification !== session) return@start
            pairingVerification = null
            cirqaPairingPhase = CirqaPairingFlow.verificationFinished(
                bandAnswered = result.outcome == de.pulselibre.wearable.cirqa.protocol.CirqaSettingsSession.Outcome.READ_COMPLETE,
                busy = result.failure == de.pulselibre.wearable.cirqa.android.ble.CirqaSettingsGattSession.Failure.BUSY,
            )
            refreshCirqaCard()
            if (cirqaPairingPhase == CirqaPairingFlow.Phase.VERIFY_BUSY) verifyGarminProtocol()
        }
    }
    private var cirqaScanMatch = false
    private var cirqaGattState = ""
    private val cirqaConnectionHistory = CirqaConnectionHistory()

    /** The layout decides "narrow" once while it is built; see [onConfigurationChanged]. */
    private var builtNarrow = false

    /**
     * A rotation is handled here instead of recreating the activity (manifest `configChanges`, A6-11): a running history download
     * and its status survive. Only when the width crosses the "narrow phone" threshold the compact layout decision is stale; then
     * the activity is rebuilt as before.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        headerStatusController?.setCompact(newConfig.screenWidthDp < 420)
        if ((newConfig.screenWidthDp < 340) != builtNarrow) recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        androidx.core.content.ContextCompat.registerReceiver(
            this, bondStateReceiver, android.content.IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        androidx.core.content.ContextCompat.registerReceiver(
            this, bluetoothStateReceiver, android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ExplicitAppExit.resumeFromLauncher(this, intent, savedInstanceState)
        if (ExplicitAppExit.isRequested(this)) { finishAffinity(); return }
        if (PendingRestoreRecovery.isRunning || PendingRestoreRecovery.failed != null) { showRestoreRecoveryNotice(); return }
        mainDashboardPollingController = MainDashboardPollingController(
            context = applicationContext,
            handler = handler,
            worker = dashboardWorker,
            latestEventId = { dashboardPollingReadPort.latestEventId() },
            isFinishing = { isFinishing },
            isDestroyed = { isDestroyed },
            isPollingStopped = { destroyed },
            isDashboardVisible = { selectedMainTab == 0 },
            isHistoryVisible = { selectedMainTab == 1 },
            onPollingTick = {
                connectionIndicatorRefresh?.invoke()
                recorderRefresh?.invoke()
            },
            onDashboardRefresh = {
                dashboardRefresh?.invoke()
                requestStreakSummaryRefresh(force = false)
            },
            onHistoryRefresh = { historyLiveRefresh?.invoke() },
            onDailyFreshnessRefresh = { refreshDailyFreshness?.invoke() },
        )
        builtNarrow = resources.configuration.screenWidthDp < 340
        val manager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        adapter = manager.adapter
        passiveScanController = PassiveBleScanController(
            adapter = adapter,
            handler = handler,
            listener = object : PassiveBleScanController.Listener {
                override fun onStateChanged(state: ScanState) {
                    status.text = "Bluetooth: ${state.name}"
                }

                override fun onResult(result: ScanResult) = showDevice(result)

                override fun onScanStopped() {
                    status.text = getString(R.string.main_scan_finished, found.size)
                    if (cirqaPairingPhase == CirqaPairingFlow.Phase.SCANNING)
                        cirqaPairingPhase = CirqaPairingFlow.scanFinished(pairingCandidates.size)
                    refreshCirqaCard()
                }

                override fun onScanFailed(errorCode: Int) {
                    status.text = getString(R.string.main_scan_failed, errorCode)
                }
            },
            scanDurationMillis = BleSafetyPolicy.scanDurationMillis,
            observer = object : PassiveBleScanController.Observer {
                override fun onResultObserved() = BleCapture.record(BleCapture.Kind.SCAN_RESULT)
                override fun onScanFailed(errorCode: Int) =
                    BleCapture.record(BleCapture.Kind.ERROR, status = errorCode)
            },
        )
        deviceStatusRefresh = DeviceStatusRefreshController(
            nowElapsedMs = android.os.SystemClock::elapsedRealtime,
            nowEpochMs = { System.currentTimeMillis() },
            statusAgeMs = {
                try {
                    dashboardPollingReadPort.latestDeviceStatusReceivedAtMs()?.let { receivedAtMs ->
                        (System.currentTimeMillis() - receivedAtMs).coerceAtLeast(0L)
                    }
                } catch (_: Exception) {
                    null
                }
            },
            mayProbe = {
                !destroyed && !ExplicitAppExit.isRequested(this) && activityInForeground &&
                    ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                        PackageManager.PERMISSION_GRANTED &&
                    adapter.isEnabled &&
                    DeviceMetadataStartPolicy.mayStart(!CirqaBleSessionGate.isAvailable(),
                        automaticHistoricalSyncActive || manualHistoricalSyncActive)
            },
            startProbe = { startStatusProbe() },
            schedule = { delayMs, _ ->
                handler.removeCallbacks(deviceStatusRefreshTick)
                handler.postDelayed(deviceStatusRefreshTick, delayMs)
            },
            cancelScheduled = { handler.removeCallbacks(deviceStatusRefreshTick) },
            onChargingEnded = {
                if (chargingResumeStartedAtMs == 0L) {
                    chargingResumeStartedAtMs = android.os.SystemClock.elapsedRealtime()
                    handler.removeCallbacks(chargingResumeTick)
                    handler.postDelayed(chargingResumeTick, 250L)
                }
            },
        )
        val palette = AppPalette.of(this)
        val ink = palette.ink
        val muted = palette.muted
        val surface = palette.background
        fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
        val mainScreenViews = MainScreenViewFactory(this, palette, ::dp)
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
            fitsSystemWindows = true
        }
        // The fixed-size backdrop scrolls away while the pinned brand/status overlay remains above it.
        val headerScaffold = MainHeaderScaffoldBuilder(this, palette, ::dp).build {
            openRunningActivity()
        }
        val header = headerScaffold.backdrop
        val headerRow = headerScaffold.brandRow
        val logo = headerScaffold.logo
        val titleSpace = headerScaffold.titleSpace
        val brand = headerScaffold.brand
        logoRef = logo
        // #649: one combined control with three touch areas: band/connection, band battery, settings.
        var wearInputs: WearableStatusReader.Inputs? = null
        val statusController = MainHeaderStatusViewController(
            context = this,
            resolveWearState = ::headerWearState,
            onSettingsRequested = {
                PersonalSettings.show(
                    context = this@MainActivity,
                    onSaved = {
                        applyConnectionMode(activityInForeground)
                        refreshBodyCardRef?.invoke()
                        // Profile deletion also removes the custom avatar; refresh without restarting.
                        bodyBatteryAvatar?.avatar?.reloadAvatar()
                        dashboardRefresh?.invoke()
                        requestStreakSummaryRefresh(force = true)
                        mainDashboardPollingController.resetDashboardRefreshWindow()
                    },
                    onRequestBackgroundLocation = { this@MainActivity.askBackgroundLocationAgain() },
                )
            }
        ).apply { setCompact(resources.configuration.screenWidthDp < 420) }
        headerStatusController = statusController
        val statusButton = statusController.view
        var wearInputsAt = 0L
        var wearInputsLoading = false
        fun refreshAvatarConnectionBorder() {
            refreshCirqaCard()
            val link = cirqaLink
            deviceOverviewRef?.let { overviewView ->
                val running = RecorderStatus.isRunning(getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE))
                overviewView.update(link, running)
                val now = System.currentTimeMillis()
                if (overviewView.isShown && now - deviceStatsLoadedAt > 20_000L) {
                    deviceStatsLoadedAt = now
                    Thread {
                        val stats = try { DeviceStatsReader(applicationContext).read(java.time.Instant.now(), java.time.ZoneId.systemDefault()) } catch (_: Exception) { null }
                        // #142/#159: newest provenance-backed values drive the battery row and every extra row.
                        val metadata = try {
                            DeviceInfoRows.withFitSoftwareVersion(dashboardPollingReadPort.latestLiveDeviceMetadata(),
                                runCatching { dashboardPollingReadPort.latestFitSoftwareVersion() }.getOrNull())
                        } catch (_: Exception) { emptyList() }
                        val liveBattery = DeviceMetadataFormat.batteryReading(metadata)
                        val battery = liveBattery ?: DeviceBatteryReader.read(applicationContext)
                        runOnUiThread {
                            if (destroyed) return@runOnUiThread
                            if (stats != null) overviewView.showStats(stats)
                            overviewView.showMetadata(metadata)
                            overviewView.showBattery(battery)
                        }
                    }.start()
                }
            }
            // Stored data only (no BLE, no sync), at most every 15 s; the per-second refresh just re-evaluates freshness.
            val now = System.currentTimeMillis()
            if (!wearInputsLoading && now - wearInputsAt > 15_000L) {
                wearInputsLoading = true
                Thread {
                    val inputs = readWearableStatusOrNull(DatabaseWearableStatusReadPort(applicationContext))
                    runOnUiThread {
                        wearInputsLoading = false
                        wearInputsAt = System.currentTimeMillis()
                        if (inputs != null) wearInputs = inputs
                        if (!destroyed) connectionIndicatorRefresh?.invoke()
                    }
                }.start()
            }
            val inputs = wearInputs
            statusController.render(link, inputs, now)
        }
        connectionIndicatorRefresh = {
            refreshAvatarConnectionBorder()
            // Band status can change independently of this screen (button, band, reconnect, or recorder).
            refreshBandActivity?.invoke()
            val running = BandActivityStore.isActiveNow(this)
            // #791: an activity just ended -> one download 3 min later (the band releases the file only then)
            if (lastBandActivityRunning && !running) {
                getSharedPreferences("historical_sync_energy_policy", MODE_PRIVATE).edit().putBoolean("after_activity_pending", true).apply()
                handler.postDelayed({ if (!destroyed) maybeStartAutomaticHistoricalSync() }, AFTER_ACTIVITY_DOWNLOAD_MS)
            }
            lastBandActivityRunning = running
            statusController.view.drawing.activityRunning = running
            logoRef?.let { l ->
                if (l.activityRunning != running) {
                    l.activityRunning = running
                    l.isClickable = running; l.isFocusable = running
                    l.importantForAccessibility = if (running) android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES else android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    l.contentDescription = if (running) getString(R.string.logo_open_activity) else null
                }
            }
        }
        headerRow.addView(statusButton, LinearLayout.LayoutParams(-2, dp(48)))
        // A fixed invisible measure-only row reserves the same space in both states. The actual row is pinned
        // separately so an active download remains visible while scrolling, below the brand block.
        val downloadIndent = if (resources.configuration.screenWidthDp < 340 || resources.configuration.fontScale >= 1.3f) 0 else dp(46)
        val downloadSpace = HistoryDownloadHeaderView(this).apply {
            tag = "header_history_download_space"
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        header.addView(downloadSpace, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); marginStart = downloadIndent })
        val downloadHeader = HistoryDownloadHeaderView(this).apply { setPadding(dp(14) + downloadIndent, 0, dp(8), 0) }
        headerDownloadStatus = downloadHeader
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(24))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(header, LinearLayout.LayoutParams(-1, -2))
                addView(root, LinearLayout.LayoutParams(-1, -2))
            })
        }
        val body = android.widget.FrameLayout(this)
        body.addView(scroll, android.widget.FrameLayout.LayoutParams(-1, -1))
        body.addView(headerRow, android.widget.FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP))
        body.addView(downloadHeader, android.widget.FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP))
        screen.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        // Pinned title bar: transparent over the backdrop, opaque page colour once the backdrop slid underneath it.
        mainHeaderScrollController = MainHeaderScrollController(
            header = header,
            headerRow = headerRow,
            titleSpace = titleSpace,
            brand = brand,
            palette = palette,
            statusButton = statusButton,
            downloadSpace = downloadSpace,
            downloadHeader = downloadHeader,
            dp = ::dp,
        ).also { it.attach(scroll) }

        val tabContent = MainTabContentBuilder(root, ::dp)
        val groupPrefs = getSharedPreferences("device_groups", MODE_PRIVATE)
        val deviceGroups = DeviceGroupBuilder(this, root, tabContent.deviceViews, tabContent.deviceGroupBodies, groupPrefs)
        val streakController = streakControllerFactoryForTest?.invoke(applicationContext)
        val streakCard = if (streakController != null) StreakSummaryView(this, streakController) else StreakSummaryView(this)
        // MainTabController owns the overview visibility; never let an async render override another tab.
        streakCard.tabShown = false
        streakSummaryView = streakCard
        val profileCard = BodyProfileCardBuilder(
            context = this,
            palette = palette,
            onShowDataInfo = {
                readDashboard(includeTotals = true) { summary ->
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.main_data_dialog_title)
                        .setMessage(getString(R.string.main_data_dialog_message, summary.samples, summary.bytes / 1024))
                        .setPositiveButton(R.string.action_close, null)
                        .show()
                }
            },
            onOpenSettings = { refresh ->
                PersonalSettings.show(
                    context = this@MainActivity,
                    onSaved = {
                        applyConnectionMode(activityInForeground)
                        refresh()
                        dashboardRefresh?.invoke()
                        requestStreakSummaryRefresh(force = true)
                        mainDashboardPollingController.resetDashboardRefreshWindow()
                    },
                    onRequestBackgroundLocation = { this@MainActivity.askBackgroundLocationAgain() },
                )
            },
            showQuickWeight = { onSaved -> showQuickWeight { onSaved(); dashboardRefresh?.invoke(); requestStreakSummaryRefresh(force = true) } },
            showBmiInfo = ::showBmiInfo,
            showEnergyInfo = { message ->
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle(R.string.energy_title)
                    .setMessage(message)
                    .setPositiveButton(R.string.action_close, null)
                    .show()
            },
        ).build()
        val bodyCard = profileCard.view
        bodyBatteryAvatar = profileCard.avatar
        bodyStressLevelBar = profileCard.stress
        bodyEnergyLevelBar = profileCard.energy
        refreshBodyCardRef = profileCard.refresh
        tabContent.addOverview(mainScreenViews.text(getString(R.string.nav_overview), DesignTokens.TAB_TITLE_SP, ink, true).apply {
            DesignTokens.heading(this, DesignTokens.TAB_TITLE_SP, ink)
        }, DesignTokens.GROUP_GAP_DP)
        tabContent.addOverview(bodyCard, DesignTokens.GROUP_GAP_DP)
        tabContent.addOverview(streakCard, DesignTokens.GROUP_GAP_DP)
        tabContent.addOverview(buildGamificationEntryCard(this, palette, ::dp) {
            startActivity(android.content.Intent(this@MainActivity, ChallengesActivity::class.java))
        }, DesignTokens.GROUP_GAP_DP)
        // One compact dashboard heading; privacy details remain accessible via the info button.
        tabContent.addOverview(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(android.widget.ImageView(this@MainActivity).apply {
                setImageDrawable(PlIcon.drawable(this@MainActivity, PlIcon.CIRQA_BAND, 20, android.graphics.Color.WHITE))
                scaleType = android.widget.ImageView.ScaleType.CENTER
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(DesignTokens.BRAND_PURPLE) }
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(10) })
            addView(mainScreenViews.text(getString(R.string.main_health_heading), DesignTokens.GROUP_TITLE_SP, ink, true).apply {
                DesignTokens.heading(this, DesignTokens.GROUP_TITLE_SP, ink)
            })
        }, 6)
        val cirqaDashboard = DashboardOverviewView(this).apply {
            openDay = { title -> showDashboardDay(this@MainActivity, title, dashboardWorker) }
        }
        fun updateCirqaDashboard() {
            readDashboard { summary ->
                cirqaDashboard.render(summary.metrics, summary.activity)
                bodyBatteryAvatar?.setBodyBattery(summary.bodyBattery)
                bodyStressLevelBar?.setStress(summary.stress)
                bodyEnergyLevelBar?.setForecast(summary.energyForecast)
            }
        }
        updateCirqaDashboard()
        dashboardRefresh = { updateCirqaDashboard() }
        tabContent.addOverview(cirqaDashboard)
        // #227/#263: compact links to analysis and the unified 24-hour view.
        MainDashboardTeaserBuilder(
            context = this,
            palette = palette,
            dp = ::dp,
            onOpenAnalyses = { selectMainTab(MainNavigationView.ANALYSEN) },
            onOpenDayTimeline = { showDayTimeline(this@MainActivity, dashboardWorker) },
        ).build().forEach { tabContent.addOverview(it, DesignTokens.GROUP_GAP_DP) }
        val cirqaHistory = HistoryOverviewView(this) { range, offset, sections, cancellation ->
            CirqaHistoryReader(this).read(range, offset = offset, sections = sections, cancellation = cancellation)
        }
        // After imports/restores every window may change: reload, but silently. Live polling only touches the newest window.
        historyRefresh = {
            cirqaHistory.refresh(silent = true)
            requestStreakSummaryRefresh(force = true)
        }
        historyLiveRefresh = { cirqaHistory.refreshLive() }
        tabContent.addHistory(cirqaHistory)
        // #227: main tab "Analysen" with the five module groups; hosts the single trend block.
        lateinit var analysenView: AnalysenView
        analysenView = AnalysenView(this, goHistory = { selectMainTab(1) }, reveal = { y -> scroll.post { scroll.smoothScrollTo(0, analysenView.top + y) } })
        tabContent.addAnalysis(analysenView, 12)
        // #792: main tab "Aktivitäten"; loads only when shown
        val activitiesView = de.pulselibre.activities.ActivitiesView(this)
        tabContent.addActivity(activitiesView)
        activitiesRefresh = { activitiesView.refresh() }
        activitiesRelease = { activitiesView.releaseMaps() }
        val deviceHeading = mainScreenViews.text(getString(R.string.main_device_heading), DesignTokens.TAB_TITLE_SP, ink, true).apply {
            DesignTokens.heading(this, DesignTokens.TAB_TITLE_SP, ink)
        }
        deviceGroups.add(deviceHeading)
        fun debugView(view: android.view.View, margin: Int = 12) {
            deviceGroups.add(view, margin)
            tabContent.debugDeviceViews.add(view)
        }
        // #172: no visible test lab tab; a 3 s long press on the CIRQA heading opens it (also as TalkBack custom action).
        // Not a security barrier: the lab stays read-only/safe by default. The former inline debug panel is no longer reachable.
        attachHiddenLongPress(deviceHeading, 3000L, getString(R.string.main_open_testlab)) { DiagnosticsSheet.show(this) }
        debugView(mainScreenViews.text("Garmin CIRQA · Passive Diagnose ohne Verbindungsaufbau", 13f, muted))
        status = mainScreenViews.text(getString(R.string.main_status_ready), 14f, muted)
        debugView(status)
        val actionButtonBuilder = MainActionButtonBuilder(this, palette, ::dp)
        fun actionButton(label: String, primary: Boolean = true, icon: PlIcon? = null, action: () -> Unit) =
            actionButtonBuilder.build(label, primary, icon, action)
        val historicalSyncStatus = HistorySyncStatusViewBuilder(
            context = this,
            palette = palette,
            // The last terminal report survives the screen, so an interrupted run stays visible as incomplete.
            initialText = getSharedPreferences("historical_sync_energy_policy", MODE_PRIVATE).getString("last_report", null)
                ?.let { SyncReportSummary.display(Strings.of(this), it) }
                ?: getString(R.string.main_hist_status_none),
            dp = ::dp,
        ).build()
        historicalSyncStatusView = historicalSyncStatus
        val syncProgress = HistorySyncProgressView(this)
        syncProgressView = syncProgress
        // Modern device overview FIRST (connection, battery, facts); the technical download block follows (#159, #172).
        val deviceOverview = DeviceOverviewView(this)
        deviceGroups.beginGroup("band", getString(R.string.dev_group_band), true)
        deviceGroups.add(deviceOverview, 8)
        deviceGroups.add(actionButton(getString(R.string.dev_band_settings_action), false) {
            BandSettingsDialog(this@MainActivity, ::dp).show()
        }, 12)
        deviceOverviewRef = deviceOverview
        // #204 phase B: discreet hint for not-yet-decoded FIT fields (only when the stored inventory has entries).
        val unknownFieldsView = UnknownFieldsView(this) // #812: shown inside "Historische Gerätedaten" (added below)
        val unknownFieldsController = UnknownFieldsRefreshController(
            context = this,
            view = unknownFieldsView,
            dp = ::dp,
            isDestroyed = { destroyed },
            dispatchToMain = { action -> runOnUiThread(action) },
        )
        val refreshUnknownFields = unknownFieldsController::refresh
        unknownFieldsView.onStatusChanged = { refreshUnknownFields() }
        deviceGroups.beginGroup("history", getString(R.string.main_hist_heading), true)
        deviceGroups.add(mainScreenViews.text(
            getString(R.string.main_hist_info),
            13f, muted
        ), 4)
        deviceGroups.add(unknownFieldsView, 0)
        deviceGroups.add(actionButton(getString(R.string.main_hist_button), true, PlIcon.HISTORY) {
            if (!HistorySyncExclusion.canStartManual(automaticHistoricalSyncActive)) {
                historicalSyncStatus.text = getString(R.string.main_auto_sync_running)
                return@actionButton
            }
            // A second press while a manual download runs (or pauses the recording) must not abort it.
            if (manualHistoricalSyncActive) {
                android.widget.Toast.makeText(this@MainActivity, getString(R.string.main_hist_running), android.widget.Toast.LENGTH_SHORT).show()
                return@actionButton
            }
            if (!ensureSyncPermissions()) return@actionButton
            if (scanning) stopScan()
            androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                .setTitle(R.string.main_hist_confirm_title)
                .setMessage(
                    getString(R.string.main_hist_confirm_message)
                )
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.main_hist_confirm_ok) { _, _ ->
                    // The dialog may have been open while an automatic run started: never close/replace it.
                    if (!HistorySyncExclusion.canStartManual(automaticHistoricalSyncActive)) {
                        historicalSyncStatus.text = getString(R.string.main_auto_sync_running)
                        return@setPositiveButton
                    }
                    if (manualHistoricalSyncActive) return@setPositiveButton
                    clearLiveFirstScheduler()
                    manualHistoricalSyncActive = true
                    historicalSyncStatus.text = getString(R.string.main_hist_running)
                    syncProgress.show(HistorySyncProgress(HistorySyncStage.CONNECTING))
                    val prefs = getSharedPreferences("historical_sync_energy_policy", MODE_PRIVATE)
                    prefs.edit().putLong("last_attempt", System.currentTimeMillis()).commit()
                    // The user's explicit download wins over a running battery/metadata read (it holds the BLE gate).
                    deviceMetadataHandle?.cancel("Historical sync takes Bluetooth ownership")
                    deviceMetadataHandle = null
                    if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.unavailable()
                    runHistoricalDownload(progress = { progress ->
                        if (!destroyed) syncProgress.show(progress)
                    }) { message ->
                        runOnUiThread {
                            manualHistoricalSyncActive = false
                            recordHistoricalSyncResult(prefs, message) // also after the screen closed (abort in onDestroy)
                            if (!destroyed) {
                                historicalSyncStatus.text = SyncReportSummary.display(Strings.of(this@MainActivity), SyncReportStore.forStorage(message))
                                syncProgress.show(HistorySyncProgress.fromReport(message))
                                historyRefresh?.invoke(); refreshDailyFreshness?.invoke()
                            }
                        }
                    }
                }
                .show()
        }, 4)
        deviceGroups.add(syncProgress, 4)
        // #637: freshness of daily history is independent of the last download report.
        val dailyFreshnessController = DailyHistoryFreshnessViewController(
            context = this,
            palette = palette,
            mutedColor = muted,
            dp = ::dp,
            isDestroyed = { destroyed },
            dispatchToMain = { action -> runOnUiThread(action) },
        )
        deviceGroups.add(dailyFreshnessController.view, 4)
        refreshDailyFreshness = dailyFreshnessController::refresh
        refreshDailyFreshness?.invoke()
        deviceGroups.add(historicalSyncStatus, 4)
        val bandActivityControls = BandActivityControlsView(
            context = this,
            palette = palette,
            mutedColor = muted,
            dp = ::dp,
            onEndRequested = endAction@{
                if (!ActivityEndButtonPolicy.isEnabled(
                        activityRunning = BandActivityStore.isActiveNow(this@MainActivity),
                        endInProgress = endingBandActivity,
                        manualSync = manualHistoricalSyncActive,
                        automaticSync = automaticHistoricalSyncActive
                    )) return@endAction
                if (!HistorySyncExclusion.canStartManual(automaticHistoricalSyncActive) || manualHistoricalSyncActive) {
                    historicalSyncStatus.text = getString(R.string.main_auto_sync_running)
                    return@endAction
                }
                if (!ensureSyncPermissions()) return@endAction
                if (scanning) stopScan()
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle(R.string.band_activity_end_title)
                    .setMessage(R.string.band_activity_end_message)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.band_activity_end_ok) { _, _ ->
                        // The band can stop independently while the confirmation dialog is open.
                        if (!BandActivityStore.isActiveNow(this@MainActivity) || endingBandActivity ||
                            manualHistoricalSyncActive || automaticHistoricalSyncActive) {
                            refreshBandActivity?.invoke()
                            return@setPositiveButton
                        }
                        // #791 (owner 29.11.): with the live recording running, end over its channel – no pause, no
                        // download, the UI follows the band's live states; the activity file comes with the next download.
                        if (AutoStartRecording.isServiceAlive(this@MainActivity) &&
                            RecorderStatus.isRunning(getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE))) {
                            try {
                                startService(Intent(this@MainActivity, CirqaContinuousRecordingService::class.java)
                                    .setAction(CirqaContinuousRecordingService.ACTION_END_ACTIVITY))
                                endingBandActivity = true
                                refreshBandActivity?.invoke()
                                historicalSyncStatus.text = getString(R.string.band_activity_ending_live)
                                return@setPositiveButton
                            } catch (_: Exception) { /* fall back to the download path below */ }
                        }
                        if (!HistorySyncExclusion.canStartManual(automaticHistoricalSyncActive)) return@setPositiveButton
                        clearLiveFirstScheduler()
                        manualHistoricalSyncActive = true
                        endingBandActivity = true
                        refreshBandActivity?.invoke()
                        historicalSyncStatus.text = getString(R.string.band_activity_ending)
                        syncProgress.show(HistorySyncProgress(HistorySyncStage.CONNECTING))
                        val prefs = getSharedPreferences("historical_sync_energy_policy", MODE_PRIVATE)
                        prefs.edit().putLong("last_attempt", System.currentTimeMillis()).commit()
                        deviceMetadataHandle?.cancel("Historical sync takes Bluetooth ownership")
                        deviceMetadataHandle = null
                        if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.unavailable()
                        runHistoricalDownload(progress = { progress -> if (!destroyed) syncProgress.show(progress) }, endActivity = true) { message ->
                            runOnUiThread {
                                manualHistoricalSyncActive = false
                                // Keep the live-command guard through retries after the end command was sent.
                                if (!message.contains("activityEnd=requested")) endingBandActivity = false
                                recordHistoricalSyncResult(prefs, message)
                                if (!destroyed) {
                                    refreshBandActivity?.invoke()
                                    historicalSyncStatus.text = SyncReportSummary.display(Strings.of(this@MainActivity), SyncReportStore.forStorage(message))
                                    syncProgress.show(HistorySyncProgress.fromReport(message))
                                    historyRefresh?.invoke(); refreshDailyFreshness?.invoke()
                                }
                            }
                        }
                    }
                    .show()
            },
        )
        val bandActivityText = bandActivityControls.activityStatus
        val endActivityButton = bandActivityControls.endAction
        // #1034: state and action sit in the band section right under the live recording, not in the history block
        deviceOverview.activitySlot.addView(bandActivityText)
        showActivityControls = {
            root.findViewWithTag<android.view.View>("device_group_body_band")?.let { body ->
                if (body.visibility != android.view.View.VISIBLE) root.findViewWithTag<android.view.View>("device_group_band")?.performClick()
            }
            scroll.post {
                val r = android.graphics.Rect(); bandActivityText.getDrawingRect(r)
                scroll.offsetDescendantRectToMyCoords(bandActivityText, r)
                scroll.smoothScrollTo(0, (r.top - dp(96)).coerceAtLeast(0))
            }
        }
        deviceOverview.activitySlot.addView(endActivityButton, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(8) })
        refreshBandActivity = {
            val active = BandActivityStore.isActiveNow(this)
            if (!active) endingBandActivity = false
            bandActivityControls.render(
                activityRunning = active,
                endInProgress = endingBandActivity,
                manualSync = manualHistoricalSyncActive,
                automaticSync = automaticHistoricalSyncActive,
            )
        }
        refreshBandActivity?.invoke()
        cirqaCard = mainScreenViews.text("CIRQA Smart Band", 15f, ink, true).apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = mainScreenViews.rounded(palette.card)
        }
        debugView(cirqaCard)
        cirqaEvidenceView = mainScreenViews.text(cirqaScanEvidence.summary(), 13f, muted).apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = mainScreenViews.rounded(palette.card)
        }
        debugView(cirqaEvidenceView)
        // The control view owns labels/icons and running-state presentation; Activity owns actions.
        lateinit var recorderControls: CirqaRecorderControlsView
        recorderControls = CirqaRecorderControlsView(
            context = this,
            onStartRequested = {
                if (ensurePermissions()) {
                    if (scanning) stopScan()
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.main_rec_confirm_title)
                        .setMessage(R.string.main_rec_confirm_message)
                        .setNegativeButton(R.string.action_cancel, null)
                        .setPositiveButton(R.string.main_rec_start) { _, _ ->
                            // Android 13+: without this permission the ongoing notification (with its stop action) stays hidden.
                            if (Build.VERSION.SDK_INT >= 33 && ActivityCompat.checkSelfPermission(this@MainActivity,
                                    Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 11)
                            }
                            try {
                                androidx.core.content.ContextCompat.startForegroundService(
                                    this@MainActivity,
                                    Intent(this@MainActivity, CirqaContinuousRecordingService::class.java)
                                        .setAction(CirqaContinuousRecordingService.ACTION_START)
                                        .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true)
                                )
                                recorderControls.showStarting()
                            } catch (_: Exception) {
                                output.text = getString(R.string.main_rec_start_failed)
                            }
                        }.show()
                }
            },
            onStopRequested = {
                try {
                    startService(Intent(this, CirqaContinuousRecordingService::class.java)
                        .setAction(CirqaContinuousRecordingService.ACTION_STOP)
                        .putExtra(CirqaContinuousRecordingService.EXTRA_USER_STOP, true))
                    recorderControls.showStopping()
                } catch (_: Exception) {
                    output.text = getString(R.string.main_rec_stop_failed)
                }
            },
            onStorageFaultAcknowledged = {
                RecorderStorageFaultStore.acknowledge(
                    getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
                )
                recorderRefresh?.invoke()
            },
        )
        deviceGroups.beginGroup("recording", getString(R.string.dev_group_recording), true, deviceOverview.recordingSlot)
        deviceGroups.add(recorderControls, 0)
        // #792: the former main tab "Daten" (export, backup, restore, reset) lives here now
        deviceGroups.beginGroup("data", getString(R.string.dev_group_data), false)
        deviceGroups.add(mainScreenViews.text(getString(R.string.dev_group_data_info), 13f, muted), 4)
        deviceGroups.add(actionButton(getString(R.string.dev_group_data_open), true, PlIcon.DATA) {
            startActivity(Intent(this, ExportActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }, 12)
        // Position-track export now lives in ExportActivity between CSV and local database.
        deviceGroups.endGroup()
        // #942: explicit exit is available only in the Device tab; task removal remains unchanged.
        deviceGroups.add(actionButton("App vollständig beenden", false) {
            confirmExplicitExit()
        }, 12)
        recorderRefresh = {
            val prefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
            val running = RecorderStatus.isRunning(prefs)
            recorderControls.showRunning(running)
            val fault = RecorderStorageFaultStore.read(prefs)
            recorderControls.showRecoveryDiagnostic(RecorderStorageRecoveryGate.diagnosticCode(prefs))
            recorderControls.showStorageFault(
                fault = fault,
                currentGeneration = prefs.getString(CirqaContinuousRecordingService.KEY_RECORDING_GENERATION, null),
                running = running,
            )
        }
        recorderRefresh?.invoke()
        val disabledFileSyncV2 = actionButton("CIRQA: FileSync V2 dauerhaft gesperrt", false) {}
        disabledFileSyncV2.isEnabled = false
        disabledFileSyncV2.isClickable = false
        disabledFileSyncV2.isFocusable = false
        disabledFileSyncV2.alpha = 0.55f
        disabledFileSyncV2.contentDescription =
            "FileSync V2 gesperrt; CIRQA hat die frühere Anfrage abgelehnt. Keine Anfrage wird gesendet."
        debugView(disabledFileSyncV2)
        devices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        debugView(devices)
        output = mainScreenViews.text("Keine Geräte verbunden.", 13f, muted).apply {
            setTextIsSelectable(true)
        }
        debugView(output)
        val nav = MainNavigationView(this, MainActivity::class.java) { selectMainTab(it) }
        mainTabController = MainTabController(
            navigation = nav,
            overviewViews = tabContent.overviewViews,
            historyViews = tabContent.historyViews,
            analysisViews = tabContent.analysisViews,
            activityViews = tabContent.activityViews,
            deviceViews = tabContent.deviceViews,
            debugDeviceViews = tabContent.debugDeviceViews,
            deviceGroupBodies = tabContent.deviceGroupBodies,
            groupPreferences = groupPrefs,
            isDebugDevicesVisible = { debugDevicesVisible },
            scroll = scroll,
            updateTitleBar = mainHeaderScrollController::updateTitleBar,
            callbacks = object : MainTabController.Callbacks {
                override fun onTabSelected(index: Int) {
                    selectedMainTab = index
                    if (index == 0) {
                        // Visibility is updated by MainTabController after this callback; refresh after layout.
                        streakSummaryView?.post { requestStreakSummaryRefresh(force = true) }
                    }
                    if (index == 0 || index == 1) {
                        mainDashboardPollingController.resetDashboardRefreshWindow()
                    }
                }

                override fun onActivitiesShown() { activitiesRefresh?.invoke() }
                override fun onActivitiesHidden() { activitiesRelease?.invoke() }
                override fun onHistoryShown() {
                    historyRefresh?.invoke()
                    refreshDailyFreshness?.invoke()
                }
                override fun onDevicesShown() {
                    recorderRefresh?.invoke()
                    refreshUnknownFields()
                    if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.viewOpened()
                }
                override fun onConnectionIndicatorsRefresh() { connectionIndicatorRefresh?.invoke() }
                override fun applyVisibleConnectionMode() {
                    if (activityInForeground) applyConnectionMode(true)
                }
            },
        )
        selectMainTab = { index -> mainTabController.select(index) }
        screen.addView(nav)
        setContentView(screen)
        scheduleUnknownFitInventoryScan()
        // #208: system bar icons must stay readable in both themes (light bars need dark icons).
        androidx.core.view.WindowCompat.getInsetsController(window, screen).apply {
            isAppearanceLightStatusBars = !palette.dark
            isAppearanceLightNavigationBars = !palette.dark
        }
        selectMainTab(savedInstanceState?.getInt("main_tab") ?: intent.getIntExtra(MainNavigationView.EXTRA_TAB, 0))
        requestBluetoothPermissionOnFirstLaunch()
        if (savedInstanceState == null) autoStartRecordingIfEnabled()
    }

    /** Opt-in from the settings: start the recording service on a fresh launch if everything is already in place. */
    /** Header wear state: evidence from respiration and pulse, short gaps bridged (owner 29.11.: no flicker). */
    private fun headerWearState(online: Boolean, inputs: WearableStatusReader.Inputs?, now: Long): WearState {
        return headerWearStateController.resolve(
            online = online,
            inputs = inputs,
            nowMs = now,
            noPulse = noPulseNow(inputs, now)
        ) {
            // #801: the status probe runs only when the Bluetooth session is free, preserving live recording.
            runOnUiThread {
                if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.manual()
            }
        }
    }

    /** #785: readings arrive but no pulse for over a minute -> header shows "not worn" (same rule as the pulse card). */
    private fun noPulseNow(inputs: WearableStatusReader.Inputs?, now: Long): Boolean {
        val rec = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        return WearInference.secondsWithoutPulse(RecorderStatus.isRunning(rec), inputs?.lastPulseMs,
            rec.getLong(CirqaContinuousRecordingService.KEY_LAST_READING_MS, 0L).takeIf { it > 0 }, now)
            ?.let { it >= 120 } == true // header: 2 min (inputs are read every 15 s; short pulse pauses while moving are normal)
    }

    /** #1049: restores the full recording on return to the app (no fresh launch); true when a START was sent. */
    private var fullStartSentAtMs = 0L

    private fun resumeRecordingIfInterrupted(): Boolean {
        if (ExplicitAppExit.isRequested(this) || !::adapter.isInitialized) return false
        // the service needs a moment to come alive; do not send a second START right after one (fresh launch, last resume)
        if (android.os.SystemClock.elapsedRealtime() - fullStartSentAtMs < 15_000L && fullStartSentAtMs > 0) return false
        val prefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        if (RecorderStorageRecoveryGate.isRequired(prefs)) return false
        val wasFull = !prefs.getBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, false) &&
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_VISIBLE_REALTIME, false)
        // #1049: a reboot or a service that ended itself clears KEY_RUNNING; the stored wish survives both.
        val interruptedFull = (wasFull && prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) &&
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false)) || AutoStartRecording.fullRecordingWanted(this)
        val granted = permissions().all { ActivityCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        val btOn = try { adapter.isEnabled } catch (_: Exception) { false }
        if (!AutoStartRecording.shouldResume(
                enabled = AutoStartRecording.isEnabled(this), interruptedFull = interruptedFull,
                userStopped = prefs.getBoolean(CirqaContinuousRecordingService.KEY_USER_STOPPED, false),
                resumeAfterSync = prefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false),
                restoreExclusive = RestoreQuiescenceGate.isExclusive() || PendingRestoreRecovery.isRunning,
                permissionsGranted = granted, bluetoothOn = btOn,
                storageRecoveryRequired = RecorderStorageRecoveryGate.isRequired(prefs),
                // a watcher / visible-realtime service is not the full recording: upgrade it
                serviceAlive = AutoStartRecording.isFullRecordingAlive(this))) return false
        return try {
            androidx.core.content.ContextCompat.startForegroundService(this,
                Intent(this, CirqaContinuousRecordingService::class.java).setAction(CirqaContinuousRecordingService.ACTION_START))
            fullStartSentAtMs = android.os.SystemClock.elapsedRealtime()
            true
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, getString(R.string.main_rec_autostart_failed), android.widget.Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun autoStartRecordingIfEnabled() {
        if (ExplicitAppExit.isRequested(this)) return
        val granted = permissions().all { ActivityCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        // A fresh heartbeat of a killed process must not block the start (#212): require the service to be alive too.
        val running = AutoStartRecording.isAlreadyRunning(
            RecorderStatus.isRunning(getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)),
            AutoStartRecording.isServiceAlive(this)
        )
        val btOn = try { adapter.isEnabled } catch (_: Exception) { false }
        // Owner 29.11.2026 (SpO2 gap after updates): a recording that was running when the process was killed (app update,
        // crash, system) resumes on the next app open even with auto-start off; a user stop clears the flag and stays off.
        val recorderPrefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        if (RecorderStorageRecoveryGate.isRequired(recorderPrefs)) return
        val wasFullRecording = !recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, false) &&
            !recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_VISIBLE_REALTIME, false)
        val interrupted = wasFullRecording && (recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) ||
            recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false)) &&
            !recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_STOP_REQUESTED, false) &&
            !AutoStartRecording.isServiceAlive(this) ||
            // #1049: after a phone restart KEY_RUNNING is gone; the stored wish brings the full recording back
            (AutoStartRecording.fullRecordingWanted(this) && !AutoStartRecording.isFullRecordingAlive(this))
        if (!AutoStartRecording.shouldStart(
                AutoStartRecording.isEnabled(this) || interrupted, true, granted, btOn, running,
                storageRecoveryRequired = RecorderStorageRecoveryGate.isRequired(recorderPrefs),
            )
        ) return
        try {
            androidx.core.content.ContextCompat.startForegroundService(this,
                Intent(this, CirqaContinuousRecordingService::class.java).setAction(CirqaContinuousRecordingService.ACTION_START))
            fullStartSentAtMs = android.os.SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            // Android may refuse (background restrictions); say so instead of failing silently.
            android.widget.Toast.makeText(this, getString(R.string.main_rec_autostart_failed), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Touch-based long press with a custom duration (View.setOnLongClickListener cannot be configured). Cancels on release,
     * on leaving the touch slop and on cancel. Adds a haptic tick when it fires and a TalkBack custom action [actionLabel].
     */
    private fun attachHiddenLongPress(view: android.view.View, durationMs: Long, actionLabel: String, action: () -> Unit) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val fire = Runnable {
            view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            action()
        }
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f; var downY = 0f
        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; handler.postDelayed(fire, durationMs) }
                android.view.MotionEvent.ACTION_MOVE ->
                    if (kotlin.math.abs(e.x - downX) > slop || kotlin.math.abs(e.y - downY) > slop) handler.removeCallbacks(fire)
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(fire)
            }
            true
        }
        androidx.core.view.ViewCompat.addAccessibilityAction(view, actionLabel) { _, _ -> action(); true }
    }

    private var selectedMainTab = 0
    private var activityInForeground = false
    private lateinit var selectMainTab: (Int) -> Unit

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("main_tab", selectedMainTab)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (restoreNoticeOnly) return
        if (intent.hasExtra(MainNavigationView.EXTRA_TAB)) {
            selectMainTab(intent.getIntExtra(MainNavigationView.EXTRA_TAB, 0))
        }
    }

    private fun permissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31)
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun ensureSyncPermissions(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = required.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            status.text = getString(R.string.main_bt_permission_needed)
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 12)
            return false
        }
        return ensureBluetoothEnabled()
    }

    /** Only called while foregrounded. Requests live first, then starts history after a sample window or timeout. */
    private fun maybeStartAutomaticHistoricalSync(verifyBondedTarget: Boolean = false) {
        if (!activityInForeground || destroyed || ExplicitAppExit.isRequested(this)) return
        val statusView = historicalSyncStatusView ?: return
        if (!liveFirstEligibleTarget(verifyBondedTarget || liveFirstState == null)) {
            if (liveFirstState != null && !manualHistoricalSyncActive && !automaticHistoricalSyncActive) {
                when {
                    ActivityCompat.checkSelfPermission(this,
                        if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_CONNECT
                        else Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
                        statusView.setText(R.string.main_live_first_permission_needed)
                    ::adapter.isInitialized && !adapter.isEnabled ->
                        statusView.setText(R.string.main_live_first_bt_off)
                    else -> statusView.setText(R.string.main_live_first_band_unavailable)
                }
            }
            handler.removeCallbacks(liveFirstHistoryTick)
            return
        }
        val prefs = getSharedPreferences("historical_sync_energy_policy", MODE_PRIVATE)
        val nowWallMs = System.currentTimeMillis()
        val nowElapsedMs = android.os.SystemClock.elapsedRealtime()
        val lastAttempt = prefs.getLong("last_attempt", 0L)
        val lastSuccess = prefs.getLong("last_success", 0L)
        val afterActivity = prefs.getBoolean("after_activity_pending", false) &&
            nowWallMs - lastAttempt >= HistoricalSyncPolicy.MIN_ATTEMPT_INTERVAL_MS
        if (!afterActivity && !HistoricalSyncPolicy.isDue(nowWallMs, lastAttempt, lastSuccess)) {
            handler.removeCallbacks(liveFirstHistoryTick)
            return
        }
        if (liveFirstState == null) liveFirstState = liveFirstStateStore.restoreOrBegin(nowElapsedMs)
        val recorderPrefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        liveFirstState = liveFirstStateStore.observe(
            liveFirstState!!,
            recorderPrefs.getLong(CirqaContinuousRecordingService.KEY_LIVE_ATTEMPT_STARTED_ELAPSED_MS, 0L),
            recorderPrefs.getLong(CirqaContinuousRecordingService.KEY_LAST_READING_ELAPSED_MS, 0L),
            nowElapsedMs,
        )
        if (liveFirstState?.durable != true) {
            statusView.setText(R.string.main_live_first_storage_error)
            handler.removeCallbacks(liveFirstHistoryTick)
            return
        }
        val scheduler = liveFirstState!!.scheduler
        val evaluation = scheduler.evaluate(nowElapsedMs)
        when (evaluation.stage) {
            LiveFirstHistoryScheduler.Stage.WAITING_FOR_LIVE -> statusView.setText(R.string.main_live_first_waiting)
            LiveFirstHistoryScheduler.Stage.LIVE_WARMUP -> statusView.text = getString(
                R.string.main_live_first_warmup, ((evaluation.nextCheckInMs ?: 0L) / 1_000L).toInt())
            LiveFirstHistoryScheduler.Stage.READY_AFTER_TIMEOUT -> statusView.setText(R.string.main_live_first_timeout)
            LiveFirstHistoryScheduler.Stage.READY_AFTER_LIVE -> Unit
            LiveFirstHistoryScheduler.Stage.DISPATCHED -> return
        }
        if (evaluation.stage == LiveFirstHistoryScheduler.Stage.READY_AFTER_LIVE ||
            evaluation.stage == LiveFirstHistoryScheduler.Stage.READY_AFTER_TIMEOUT) {
            // A live recorder owns the BLE session and runHistoricalDownload pauses it safely.
            // Another short BLE operation must finish before history can claim the transport.
            if (LiveFirstHistoryScheduler.shouldWaitForTransport(
                    reservationPending = CirqaBleSessionGate.snapshot().reservationId != null,
                    transportBusy = CirqaBleSessionGate.isBusy(),
                    liveRecorderAlive = AutoStartRecording.isServiceAlive(this),
                )) {
                if (liveFirstBlockedSinceElapsedMs == 0L) liveFirstBlockedSinceElapsedMs = nowElapsedMs
                if (nowElapsedMs - liveFirstBlockedSinceElapsedMs >= RECORDING_PAUSE_TIMEOUT_MS) {
                    statusView.setText(R.string.main_live_first_transport_busy)
                    handler.removeCallbacks(liveFirstHistoryTick)
                    return // retry on the next foreground entry; never overlap BLE owners
                }
                handler.removeCallbacks(liveFirstHistoryTick)
                handler.postDelayed(liveFirstHistoryTick, 500L)
                return
            }
            if (scheduler.claimDispatch(nowElapsedMs)) {
                // Clear the live window first, then commit the cooldown immediately before dispatch.
                // If either durable write fails, history is not started.
                if (!clearLiveFirstScheduler()) {
                    statusView.setText(R.string.main_live_first_storage_error)
                    handler.removeCallbacks(liveFirstHistoryTick)
                    return
                }
                if (!prefs.edit().putLong("last_attempt", nowWallMs)
                        .putBoolean("after_activity_pending", false).commit()) {
                    statusView.setText(R.string.main_live_first_storage_error)
                    handler.removeCallbacks(liveFirstHistoryTick)
                    return
                }
                automaticHistoricalSyncActive = true
                statusView.setText(R.string.main_auto_sync_running)
                syncProgressView?.show(HistorySyncProgress(HistorySyncStage.CONNECTING))
                runHistoricalDownload(progress = { progress ->
                    if (!destroyed) syncProgressView?.show(progress)
                }) { message ->
                    runOnUiThread {
                        automaticHistoricalSyncActive = false
                        // Only the transport is awaited here; queued FIT decode/import remains independent.
                        recordHistoricalSyncResult(prefs, message)
                        if (destroyed) return@runOnUiThread
                        statusView.text = SyncReportSummary.display(Strings.of(this), SyncReportStore.forStorage(message))
                        syncProgressView?.show(HistorySyncProgress.fromReport(message))
                        historyRefresh?.invoke(); refreshDailyFreshness?.invoke()
                    }
                }
                return
            }
        }
        handler.removeCallbacks(liveFirstHistoryTick)
        handler.postDelayed(liveFirstHistoryTick, 1_000L)
    }

    private fun liveFirstEligibleTarget(verifyBondedTarget: Boolean): Boolean {
        if (!HistorySyncExclusion.canStartAutomatic(manualHistoricalSyncActive) || automaticHistoricalSyncActive ||
            !HistoricalSyncPolicy.AUTOMATIC_SYNC_ENABLED ||
            ActivityCompat.checkSelfPermission(this,
                if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_CONNECT
                else Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ||
            !::adapter.isInitialized || !adapter.isEnabled) return false
        if (!verifyBondedTarget) return true
        return try {
            adapter.bondedDevices.orEmpty().count { it.name?.contains("CIRQA", ignoreCase = true) == true } == 1
        } catch (_: SecurityException) { false }
    }

    private fun clearLiveFirstScheduler(): Boolean {
        handler.removeCallbacks(liveFirstHistoryTick)
        liveFirstState = null
        liveFirstBlockedSinceElapsedMs = 0L
        return liveFirstStateStore.clear()
    }

    private fun scheduleHandlerTimeout(delayMs: Long, action: () -> Unit): () -> Unit {
        handlerScheduleForTest?.let { return it(delayMs, action) }
        val runnable = Runnable(action)
        handler.postDelayed(runnable, delayMs)
        return { handler.removeCallbacks(runnable) }
    }

    private fun scheduleHistoryRetry(delayMs: Long, action: () -> Unit) {
        val scheduler = historyRetrySchedulerForTest
        if (scheduler != null) {
            scheduler(delayMs, action)
            return
        }
        handler.postDelayed(action, delayMs)
    }

    /**
     * One history download; a failure at connection setup before the band accepted the sync (GATT 133, CCCD error) is
     * repeated once after a pause (#637, [HistorySyncRetryPolicy]). [onResult] gets only the final report.
     */
    private fun runHistoricalDownload(
        progress: (HistorySyncProgress) -> Unit,
        attempt: Int = 1,
        endActivity: Boolean = false,
        recordingPaused: Boolean = false,
        maintenanceWasBusy: Boolean = false,
        maintenanceLease: DashboardWorkerWatch.HistoricalSyncLease? = null,
        bleReservation: CirqaBleReservation? = null,
        logicalGeneration: Int? = null,
        logicalManualSync: Boolean? = null,
        logicalAutomaticSync: Boolean? = null,
        onResult: (String) -> Unit
    ) {
        val requestedGeneration = logicalGeneration
        if (requestedGeneration != null && !historyDownloadHeaderController.isCurrent(requestedGeneration)) {
            syncLog("history request dropped: stale logical generation attempt=$attempt")
            // Defensive cleanup: a stale caller may already have passed a retained reservation or lease.
            maintenanceLease?.release()
            bleReservation?.let(::releaseHistoryReservation)
            if (recordingPaused && !destroyed) {
                runOnUiThread { if (!destroyed) resumeRecordingAfterHistoryTransport(recordingWasPaused = true) }
            }
            return
        }
        // Retries keep the original request intent even after the interim long-wait result cleared the UI flags.
        val manualIntent = logicalManualSync ?: manualHistoricalSyncActive
        val automaticIntent = logicalAutomaticSync ?: automaticHistoricalSyncActive
        val acceptedReservation = bleReservation ?: CirqaBleSessionGate.reserveHistory(
            if (manualIntent)
                de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.MANUAL_SYNC
            else de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.HISTORY,
        )
        if (acceptedReservation == null) {
            if (recordingPaused && !destroyed) resumeRecordingAfterHistoryTransport(recordingWasPaused = true)
            // A history request that was already admitted keeps ownership; never force a second parallel
            // session or surface the internal BLE reservation as a technical error to the user.
            syncLog("history request already admitted/running: keep existing request")
            onResult(getString(R.string.main_hist_already_requested))
            return
        }
        // A new logical request claims its generation as soon as its admission reservation succeeds,
        // before maintenance/owner waits. A retry carries its original generation explicitly.
        val gen = requestedGeneration ?: historyDownloadHeaderController.beginAttempt(1)
        if (!historyDownloadHeaderController.isCurrent(gen)) {
            releaseHistoryReservation(acceptedReservation)
            syncLog("history request dropped: stale after admission reservation attempt=$attempt")
            return
        }
        fun deliverResult(message: String) {
            if (historyDownloadHeaderController.isCurrent(gen)) onResult(message)
            else syncLog("stale history result dropped attempt=$attempt")
        }
        if (attempt == 1) deferredRetry = null // a new download supersedes a waiting retry
        if (pendingHistoryReservation == null || pendingHistoryReservation === acceptedReservation) {
            pendingHistoryReservation = acceptedReservation
        }
        if (maintenanceLease == null) {
            // Reserve both domains at admission: DB maintenance cannot start, and a new BLE job cannot
            // slip into the gap while this history request waits for the maintenance worker.
            historicalSyncStatusView?.setText(R.string.main_hist_waiting_for_database)
            val lease = DashboardWorkerWatch.reserveHistoricalSync()
            val maintenanceWasBusyAtRequest = DashboardWorkerWatch.isMaintenanceBusy()
            if (maintenanceWasBusyAtRequest) syncLog("wait: database maintenance busy")
            Thread({
                val idle = DashboardWorkerWatch.awaitMaintenanceIdle(HISTORY_MAINTENANCE_WAIT_MS)
                runOnUiThread {
                    when {
                        !historyDownloadHeaderController.isCurrent(gen) -> {
                            lease.release()
                            releaseHistoryReservation(acceptedReservation)
                            syncLog("history request dropped: stale before maintenance wait completed attempt=$attempt")
                        }
                        !idle -> {
                            syncLog("wait: database maintenance timeout step=${DashboardWorkerWatch.maintenanceStep()}")
                            lease.release()
                            releaseHistoryReservation(acceptedReservation)
                            if (recordingPaused && !destroyed) resumeRecordingAfterHistoryTransport(recordingWasPaused = true)
                            deliverResult("CIRQA historical sync: terminal=failed,reason=database-maintenance-busy")
                        }
                        destroyed -> {
                            lease.release()
                            releaseHistoryReservation(acceptedReservation)
                            deliverResult("CIRQA historical sync: terminal=failed,reason=screen-closed-before-connect")
                        }
                        else -> runHistoricalDownload(
                            progress = progress,
                            attempt = attempt,
                            endActivity = endActivity,
                            recordingPaused = recordingPaused,
                            maintenanceWasBusy = maintenanceWasBusy || maintenanceWasBusyAtRequest,
                            maintenanceLease = lease,
                            bleReservation = acceptedReservation,
                            logicalGeneration = gen,
                            logicalManualSync = manualIntent,
                            logicalAutomaticSync = automaticIntent,
                            onResult = onResult
                        )
                    }
                }
            }, "pulselibre-history-maintenance-wait").start()
            return
        }
        val transportOwner = CirqaBleSessionGate.snapshot().ownerKind
        if (transportOwner != null && transportOwner !=
            de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.LIVE) {
            historicalSyncStatusView?.setText(R.string.main_hist_waiting_for_transport)
            syncLog("wait: transport owner=${transportOwner.name}")
            val transportWaiter = HistoryTransportOwnerWaiter(
                HISTORY_TRANSPORT_WAIT_TIMEOUT_MS,
                ::scheduleHandlerTimeout,
            )
            val readiness = transportWaiter.awaitOwnerRelease(
                reservation = acceptedReservation,
                onReleased = {
                    runOnUiThread {
                        if (destroyed || pendingHistoryReservation !== acceptedReservation) {
                            maintenanceLease.release()
                            releaseHistoryReservation(acceptedReservation)
                            deliverResult("CIRQA historical sync: terminal=failed,reason=screen-closed-before-connect")
                        } else if (!historyDownloadHeaderController.isCurrent(gen)) {
                            maintenanceLease.release()
                            releaseHistoryReservation(acceptedReservation)
                            syncLog("history request dropped: stale during owner wait attempt=$attempt")
                        } else {
                            runHistoricalDownload(
                                progress = progress,
                                attempt = attempt,
                                endActivity = endActivity,
                                recordingPaused = recordingPaused,
                                maintenanceWasBusy = maintenanceWasBusy,
                                maintenanceLease = maintenanceLease,
                                bleReservation = acceptedReservation,
                                logicalGeneration = gen,
                                logicalManualSync = manualIntent,
                                logicalAutomaticSync = automaticIntent,
                                onResult = onResult,
                            )
                        }
                    }
                },
                onTimeout = {
                    if (pendingHistoryReservation === acceptedReservation) {
                        if (!historyDownloadHeaderController.isCurrent(gen)) {
                            syncLog("history request dropped: stale at transport timeout attempt=$attempt")
                            maintenanceLease.release()
                            releaseHistoryReservation(acceptedReservation)
                        } else {
                            syncLog("wait: transport timeout owner=${CirqaBleSessionGate.snapshot().ownerKind}")
                            maintenanceLease.release()
                            releaseHistoryReservation(acceptedReservation)
                            if (!destroyed) {
                                if (recordingPaused) resumeRecordingAfterHistoryTransport(recordingWasPaused = true)
                                deliverResult("CIRQA historical sync: terminal=failed,reason=bluetooth-transport-busy")
                            }
                        }
                    }
                },
            )
            if (readiness == de.pulselibre.wearable.core.WearableSessionCoordinator.ReservationReadiness.STALE) {
                maintenanceLease.release()
                releaseHistoryReservation(acceptedReservation)
                if (recordingPaused && !destroyed) resumeRecordingAfterHistoryTransport(recordingWasPaused = true)
                deliverResult("CIRQA historical sync: terminal=failed,reason=history-reservation-stale")
            }
            return
        }
        fun updateHeader(p: HistorySyncProgress, begin: Boolean = false) = runOnUiThread {
            if (destroyed) return@runOnUiThread
            if (begin) {
                if (!historyDownloadHeaderController.beginHeader(gen, attempt)) return@runOnUiThread
            } else if (!historyDownloadHeaderController.accepts(gen, attempt)) return@runOnUiThread
            headerDownloadStatus?.show(p)
            if (!p.isRunning) historyDownloadHeaderController.finishHeader(gen, attempt)
        }
        updateHeader(HistorySyncProgress(HistorySyncStage.CONNECTING), begin = true)
        pauseRecordingForSync(recordingPaused, onBusy = { reason ->
            maintenanceLease.release()
            releaseHistoryReservation(acceptedReservation)
            updateHeader(HistorySyncProgress(HistorySyncStage.FAILED))
            deliverResult("CIRQA historical sync: terminal=failed,reason=$reason")
        }) { paused ->
        fun failBeforeTransport(reason: String) {
            maintenanceLease.release()
            releaseHistoryReservation(acceptedReservation)
            if (paused) resumeRecordingAfterHistoryTransport(recordingWasPaused = true)
            deliverResult("CIRQA historical sync: terminal=failed,reason=$reason")
        }
        val identity = WearableIdentity(CirqaWearableProfile.IDENTITY_ID)
        historicalDownloadHandle?.cancel("A newer historical sync replaced this attempt")
        val session = try {
            WearableAdapters.openCanonicalSession(this, identity)
        } catch (failure: Exception) {
            failBeforeTransport("session-open-${failure.javaClass.simpleName}")
            return@pauseRecordingForSync
        }
        if (session == null) {
            failBeforeTransport("no-wearable-adapter")
            return@pauseRecordingForSync
        }
        try {
            session.bindTransportReservation(acceptedReservation)
        } catch (failure: Exception) {
            session.close()
            failBeforeTransport("reservation-bind-${failure.javaClass.simpleName}")
            return@pauseRecordingForSync
        }
        historicalDownloadHandle = null
        syncLog("download start attempt=$attempt endActivity=$endActivity recordingPaused=$paused")
        val bandActivity = { code: Int ->
            BandActivityStore.recordCode(getSharedPreferences(BandActivityStore.PREFS, MODE_PRIVATE), code, System.currentTimeMillis())
            runOnUiThread { if (!destroyed) { refreshBandActivity?.invoke(); dashboardRefresh?.invoke(); requestStreakSummaryRefresh(force = true); syncPositionTrackWithBand(); connectionIndicatorRefresh?.invoke() } }
        }
        when (session) {
            is CirqaWearableSession -> session.onBandActivity = bandActivity
            is CanonicalWearableSession -> session.onBandActivity = bandActivity
        }
        var syncFinishedSynchronously = false
        fun handleResult(message: String) {
            syncFinishedSynchronously = true
            if (!historyDownloadHeaderController.isCurrent(gen)) {
                syncLog("stale history result dropped attempt=$attempt")
                return
            }
            historicalDownloadHandle = null
            maintenanceLease.release()
            // #791 (S10 29.11.): the probe also reports progress ("ML-Test: Verbinde …", 5024 host data) through this
            // callback; treating those as the end restarted the recording 2 s into the download -> "Bluetooth belegt".
            syncLog("download result attempt=$attempt " + SyncLogLine.of(message))
            BandActivityStore.record(getSharedPreferences(BandActivityStore.PREFS, MODE_PRIVATE), message, System.currentTimeMillis())
            runOnUiThread { if (!destroyed) { refreshBandActivity?.invoke(); dashboardRefresh?.invoke(); requestStreakSummaryRefresh(force = true); syncPositionTrackWithBand() } }
            val delay = HistorySyncRetryPolicy.delayFor(message, attempt)
            // A quick retry (8 s) keeps the recording paused and the BLE reservation; before a long wait
            // or at the end it runs again. Long waits release the reservation so live can reconnect and
            // re-enter normal History admission when the retry becomes due.
            val keepPaused = HistorySyncRetryPolicy.keepsPausedAndReservation(delay)
            val retainedReservation = if (keepPaused) acceptedReservation else null
            if (delay != null && !keepPaused) {
                releaseHistoryReservation(acceptedReservation)
                syncLog("retry reservation released for long wait delayMs=$delay")
            }
            syncLog("retry delayMs=$delay keepPaused=$keepPaused")
            if (!keepPaused) runOnUiThread { resumeRecordingAfterHistoryTransport(recordingWasPaused = paused) }
            if (delay != null) {
                runOnUiThread {
                    if (!destroyed) historicalSyncStatusView?.setText(R.string.main_hist_waiting_for_transport)
                }
                // the waiting report is shown meanwhile, so a busy band does not look like a hang
                if (delay > HistorySyncRetryPolicy.DELAY_MS) {
                    updateHeader(HistorySyncProgress.fromReport(message))
                    deliverResult(message)
                }
                // #803/7: once stop or save went out, a repeat only fetches files – it never sends end commands again,
                // because by then a new activity could be running on the band.
                val retryEnd = endActivity && message.contains("activityEnd=requested")
                if (paused && keepPaused) pausedRetryPending = true
                scheduleHistoryRetry(delay) {
                    pausedRetryPending = false
                    when {
                        destroyed -> {
                            retainedReservation?.let(::releaseHistoryReservation)
                            deliverResult(message)
                            if (paused && keepPaused) restartRecordingAfterSync()
                        }
                        !historyDownloadHeaderController.isCurrent(gen) -> {
                            // #803/8: another download started meanwhile and owns the band and the probe
                            syncLog("retry dropped: newer download")
                            retainedReservation?.let(::releaseHistoryReservation)
                            if (paused && keepPaused) restartRecordingAfterSync()
                        }
                        HistorySyncRetryPolicy.waitForForeground(activityInForeground, paused && keepPaused) -> {
                            // #1061: never stop the recording from the background; it could not be restarted
                            syncLog("retry deferred: app in background")
                            deferredRetry = {
                                if (historyDownloadHeaderController.isCurrent(gen))
                                    runHistoricalDownload(progress, attempt + 1, endActivity = retryEnd,
                                        recordingPaused = false, maintenanceWasBusy = maintenanceWasBusy,
                                        bleReservation = retainedReservation, logicalGeneration = gen,
                                        logicalManualSync = manualIntent, logicalAutomaticSync = automaticIntent,
                                        onResult = onResult)
                                else {
                                    retainedReservation?.let(::releaseHistoryReservation)
                                    syncLog("retry dropped: newer download")
                                }
                            }
                        }
                        else -> runHistoricalDownload(progress, attempt + 1, endActivity = retryEnd,
                            recordingPaused = paused && keepPaused, maintenanceWasBusy = maintenanceWasBusy,
                            bleReservation = retainedReservation, logicalGeneration = gen,
                            logicalManualSync = manualIntent, logicalAutomaticSync = automaticIntent,
                            onResult = onResult)
                    }
                }
            } else {
                releaseHistoryReservation(acceptedReservation)
                updateHeader(HistorySyncProgress.fromReport(message))
                deliverResult(message)
                val deferredMaintenance = DashboardWorkerWatch.consumeDeferredMaintenanceRequest()
                // The BLE operation ends once the verified files are durably journaled. Decode,
                // generation activation and SQLite writes run independently on the maintenance worker.
                handler.postDelayed({ if (!destroyed) schedulePendingFitImports() }, 250L)
                if (maintenanceWasBusy || deferredMaintenance) runOnUiThread {
                    handler.postDelayed({ if (!destroyed) scheduleUnknownFitInventoryScan() }, POST_SYNC_MAINTENANCE_DELAY_MS)
                }
            }
        }
        val operationHandle = try { session.syncHistory(
            reason = if (automaticIntent) WearableSyncReason.AUTOMATIC else WearableSyncReason.MANUAL,
            listener = WearableEventListener { event ->
                if (!historyDownloadHeaderController.isCurrent(gen)) {
                    syncLog("stale history callback dropped attempt=$attempt")
                    return@WearableEventListener
                }
                when (event) {
                    is WearableEvent.Progress -> {
                        if (event.operation != WearableOperation.HISTORICAL_SYNC) return@WearableEventListener
                        runOnUiThread {
                            if (!destroyed) historicalSyncStatusView?.setText(R.string.main_hist_running)
                        }
                        val stage = event.stage?.let { runCatching { HistorySyncStage.valueOf(it) }.getOrNull() }
                            ?: return@WearableEventListener
                        val p = HistorySyncProgress(stage, event.completed?.toInt(), event.total?.toInt())
                        progress(p)
                        // Terminal attempts may be retried; only the logical run's terminal callback clears the header.
                        if (p.isRunning) updateHeader(p)
                    }
                    is WearableEvent.SessionEnded -> handleResult(event.summary)
                    is WearableEvent.Failed -> handleResult(event.failure.safeMessage)
                    is WearableEvent.Metadata, is WearableEvent.Measurement, is WearableEvent.ActivityChanged,
                    is WearableEvent.Completed, is WearableEvent.Status -> Unit
                }
            },
        ) } catch (failure: Exception) {
            handleResult("CIRQA historical sync: terminal=failed,reason=sync-start-${failure.javaClass.simpleName}")
            return@pauseRecordingForSync
        }
        if (!syncFinishedSynchronously) historicalDownloadHandle = operationHandle
        }
    }

    /**
     * The recording service and a history download cannot share the band (one BLE session). If the recording runs, it is
     * stopped, the download runs once the session is free, and the caller starts it again afterwards; [block] learns
     * whether the recording was paused.
     */
    /** #788: follow the band – track while it reports an unfinished activity, stop once it is saved or gone. */
    private fun syncPositionTrackWithBand() {
        if (ExplicitAppExit.isRequested(this)) return
        val enabled = PositionTracking.isEnabled(this)
        val active = BandActivityStore.isActiveNow(this)
        val tracking = PositionTracking.liveSession(this) != null
        when (PositionTrackFollowPolicy.decide(
            trackingEnabled = enabled,
            bandActivityActive = active,
            trackRunning = tracking,
            hasLocationPermission = hasLocationPermission()
        )) {
            PositionTrackFollowAction.NO_OP -> Unit
            PositionTrackFollowAction.REQUEST_LOCATION_PERMISSION ->
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                    13
                )
            PositionTrackFollowAction.START -> startPositionTrack()
            PositionTrackFollowAction.STOP -> stopPositionTrack()
        }
    }

    /**
     * #791 (owner decision 29.11.2026): the recorder starts the position track when the band reports an activity, also
     * with the app closed. Android gives such a service location only with "Allow all the time", so ask once, with an
     * explanation, when the track is switched on. A refusal is respected; the track then starts on the next app open.
     */
    /** #791: from the settings dialog – ask again; if Android no longer shows the prompt, open the app's permission page. */
    private fun openRunningActivity() {
        selectMainTab(2)
        showActivityControls?.invoke()
    }

    fun askBackgroundLocationAgain() {
        if (!hasLocationPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 13)
            return
        }
        getSharedPreferences("position_tracking", MODE_PRIVATE).edit().putBoolean("bg_location_asked", false).apply()
        maybeAskBackgroundLocation()
    }

    private fun maybeAskBackgroundLocation() {
        if (Build.VERSION.SDK_INT < 29 || !de.pulselibre.positiontracking.PositionTracking.isEnabled(this) || !hasLocationPermission()) return
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("position_tracking", MODE_PRIVATE)
        if (prefs.getBoolean("bg_location_asked", false)) return
        prefs.edit().putBoolean("bg_location_asked", true).apply()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.pos_bg_title)
            .setMessage(R.string.pos_bg_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.pos_bg_ok) { _, _ ->
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 14)
            }.show()
    }

    private fun hasLocationPermission() =
        ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun startPositionTrack() {
        try {
            androidx.core.content.ContextCompat.startForegroundService(this,
                Intent(this, de.pulselibre.positiontracking.PositionTrackingService::class.java)
                    .setAction(de.pulselibre.positiontracking.PositionTrackingService.ACTION_START))
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, getString(R.string.pos_start_failed), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun stopPositionTrack() {
        if (de.pulselibre.positiontracking.PositionTracking.liveSession(this) == null) return
        try {
            startService(Intent(this, de.pulselibre.positiontracking.PositionTrackingService::class.java)
                .setAction(de.pulselibre.positiontracking.PositionTrackingService.ACTION_STOP))
        } catch (_: Exception) {}
    }

    private fun pauseRecordingForSync(alreadyPaused: Boolean, onBusy: (reason: String) -> Unit, block: (paused: Boolean) -> Unit) {
        if (alreadyPaused) { block(true); return }
        if (!AutoStartRecording.isServiceAlive(this)) { syncLog("pause: recording not running"); block(false); return }
        syncLog("pause: stopping recording")
        // owner 29.11.: an update/kill during the download must not leave the recording off – remembered until it runs again
        val recorderPrefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        val previousResumeAfterSync = recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false)
        val previousLiveRestartAfterHistory = recorderPrefs.getBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, false)
        val resumeMarkerSaved = recorderPrefs.edit()
            .putBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, true)
            .putBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, true)
            .commit()
        if (!resumeMarkerSaved) {
            syncLog("pause: failed to persist live resume marker")
            onBusy("recording-resume-marker-not-durable")
            return
        }
        try {
            startService(Intent(this, CirqaContinuousRecordingService::class.java).setAction(CirqaContinuousRecordingService.ACTION_STOP))
        } catch (_: Exception) {
            syncLog("pause: recording stop request failed")
            // No history session will be opened, so discard the marker we just wrote. If this
            // cleanup itself fails, the conservative stale marker is harmless: service startup
            // consumes it only after its normal sync-resume path.
            recorderPrefs.edit()
                .putBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, previousResumeAfterSync)
                .putBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, previousLiveRestartAfterHistory)
                .commit()
            onBusy("recording-stop-request-failed")
            return
        }
        historicalSyncStatusView?.text = getString(R.string.main_hist_recording_paused)
        val deadline = android.os.SystemClock.elapsedRealtime() + RECORDING_PAUSE_TIMEOUT_MS
        fun poll() {
            val free = !CirqaBleSessionGate.isBusy() && !AutoStartRecording.isServiceAlive(this)
            if (free) {
                syncLog("pause: session free")
                // short pause so the band sees the recording link closed before the sync connects
                handler.postDelayed({ block(true) }, RECORDING_SETTLE_MS)
            } else if (android.os.SystemClock.elapsedRealtime() > deadline) {
                // #791: never open a second BLE session next to a recording that did not let go of the band
                syncLog("pause: timeout, gateBusy=${CirqaBleSessionGate.isBusy()}")
                restartRecordingAfterSync()
                onBusy("recording-busy")
            } else handler.postDelayed({ poll() }, 500L)
        }
        poll()
    }

    /** #791: pause/download/restart steps in the local log (exportable diagnostics), never logcat.
     * SQLite can be busy while FIT maintenance/import holds the writer. Queue this diagnostic write on the
     * existing dashboard worker so a history-button click never waits for a database lock on the UI thread.
     */
    private fun syncLog(step: String) {
        try {
            dashboardWorker.execute {
                try { CirqaLocalLog(applicationContext).append("sync_step", mapOf("step" to step)) }
                catch (_: Exception) {}
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // The screen worker has already shut down; this best-effort diagnostic is not sync-critical.
        }
    }

    private fun restartRecordingAfterSync(): Boolean {
        if (ExplicitAppExit.isRequested(this)) return false
        val alive = AutoStartRecording.isServiceAlive(this)
        syncLog("restart recording: alreadyRunning=$alive")
        val state = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        if (RecorderStorageRecoveryGate.isRequired(state)) {
            syncLog("restart recording: storage recovery required (fail-closed)")
            state.edit {
                putBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false)
                putBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, false)
            }
            return false
        }
        if (alive) {
            state.edit {
                putBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false)
                putBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, false)
            }
            return true
        }
        val wasWatcher = state.getBoolean(CirqaContinuousRecordingService.KEY_ACTIVITY_WATCH, false)
        val wasVisibleRealtime = state.getBoolean(CirqaContinuousRecordingService.KEY_VISIBLE_REALTIME, false)
        val action = when {
            // #1049: user's full-recording wish wins over stale watch/realtime flags
            AutoStartRecording.fullRecordingWanted(this) -> CirqaContinuousRecordingService.ACTION_START
            !wasWatcher && !wasVisibleRealtime -> CirqaContinuousRecordingService.ACTION_START
            activityInForeground && selectedMainTab == 0 -> CirqaContinuousRecordingService.ACTION_VISIBLE_REALTIME
            activityInForeground -> CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH
            BackgroundActivityDetection.isEnabled(this) -> CirqaContinuousRecordingService.ACTION_ACTIVITY_WATCH
            else -> CirqaContinuousRecordingService.ACTION_STOP
        }
        if (action == CirqaContinuousRecordingService.ACTION_STOP) {
            syncLog("restart recording: not wanted (stop)")
            state.edit {
                putBoolean(CirqaContinuousRecordingService.KEY_RESUME_AFTER_SYNC, false)
                putBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, false)
            }
            return true
        }
        try {
            androidx.core.content.ContextCompat.startForegroundService(this,
                Intent(this, CirqaContinuousRecordingService::class.java).setAction(action))
            syncLog("restart recording: sent action=$action")
            return true
        } catch (e: Exception) {
            // #1061: name why the restart failed (class only, no message text)
            syncLog("restart recording failed: action=$action error=${e.javaClass.simpleName} foreground=$activityInForeground")
            if (HistorySyncRetryPolicy.deferRestart(activityInForeground)) {
                // Android forbids starting a foreground service from the background; the next app open restarts it.
                deferredRecordingRestart = true
                RecordingPausedNotice.show(this)
                syncLog("restart recording deferred: app in background")
                return false
            } else {
                android.widget.Toast.makeText(this, getString(R.string.main_rec_autostart_failed), android.widget.Toast.LENGTH_LONG).show()
                return false
            }
        }
    }

    private fun resumeRecordingAfterHistoryTransport(recordingWasPaused: Boolean) {
        if (liveRecordingHandover != null) return
        if (!activityInForeground || destroyed) {
            if (recordingWasPaused) {
                deferredRecordingRestart = true
                RecordingPausedNotice.show(this)
            }
            return
        }
        val handover = LiveRecordingHandover(
            nowElapsedMs = android.os.SystemClock::elapsedRealtime,
            // A History request owns admission through maintenance waits and retry gaps, even
            // when no GATT handle is currently open.
            transportOwned = { !CirqaBleSessionGate.isAvailable() },
            canRequestLive = {
                activityInForeground && !destroyed && !ExplicitAppExit.isRequested(this) &&
                    permissions().all { ActivityCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED } &&
                    ::adapter.isInitialized && adapter.isEnabled &&
                    !RestoreQuiescenceGate.isExclusive() && !PendingRestoreRecovery.isRunning
            },
            schedule = { delayMs, action -> handler.postDelayed(action, delayMs) },
            requestLive = {
                liveRecordingHandover = null
                if (recordingWasPaused) restartRecordingAfterSync() else applyConnectionMode(true)
            },
            defer = {
                liveRecordingHandover = null
                if (recordingWasPaused) {
                    deferredRecordingRestart = true
                    RecordingPausedNotice.show(this)
                }
                syncLog("live resume deferred: historical BLE transport did not become quiescent")
            },
            onLiveRequested = { delayMs -> syncLog("live request after history transport delayMs=$delayMs") },
        )
        liveRecordingHandover = handover
        handover.onTransportEnded()
    }

    private fun recordHistoricalSyncResult(
        preferences: android.content.SharedPreferences,
        report: String
    ) {
        // #637: keep the diagnosis (terminal state, pull results) readable instead of cutting it at 4000 characters.
        preferences.edit().putString("last_report", SyncReportStore.forStorage(report))
            .putLong("last_report_at", System.currentTimeMillis()).apply()
        if (report.contains("runDrained=true") && report.contains("incompleteReason=none")) {
            preferences.edit().putLong("last_success", System.currentTimeMillis()).apply()
        }
    }

    private fun releaseHistoryReservation(reservation: CirqaBleReservation) {
        if (pendingHistoryReservation === reservation) pendingHistoryReservation = null
        CirqaBleSessionGate.releaseReservation(reservation)
    }

    /** Ask once on first launch; never turn Bluetooth on or initiate a connection. */
    private fun requestBluetoothPermissionOnFirstLaunch() {
        val missing = permissions().filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return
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
     * #142/#159/#1184: one bounded, read-only metadata query at a time. GATT battery and device
     * information are read first; the Garmin `GDIDeviceStatus` query runs only as a fallback. Every
     * observed value is persisted with its source and timestamp. No device writes beyond the
     * approved status query, no pairing, reset, or CLOSE_ALL.
     */
    private fun startStatusProbe() {
        deviceMetadataHandle?.cancel("A newer metadata refresh replaced this attempt")
        deviceMetadataHandle = null
        val identity = WearableIdentity(CirqaWearableProfile.IDENTITY_ID)
        val session = WearableAdapters.registry(this).adapterFor(identity)?.openSession(identity)
            ?: throw IllegalStateException("No wearable adapter for status refresh")
        var reported = false
        val events = WearableEventListener { event -> runOnUiThread {
            if (destroyed) return@runOnUiThread
            when (event) {
                is WearableEvent.Metadata -> {
                    val values = event.values.map {
                        LiveDeviceMetadata(it.fieldKey, it.valueText, it.unit, it.source, it.observedAtEpochMillis)
                    }
                    if (values.isNotEmpty()) {
                        reported = true
                        if (activityInForeground) deviceStatusRefresh.probeSucceeded(values)
                        else deviceStatusRefresh.stopped()
                        deviceStatsLoadedAt = 0L // force the next refresh to reload from the store
                        connectionIndicatorRefresh?.invoke()
                        dashboardWorker.execute {
                            try { pollDatabase.storeLiveDeviceMetadata(values) } catch (_: Exception) {}
                        }
                    }
                }
                is WearableEvent.Status -> if (::status.isInitialized) status.text = event.message
                is WearableEvent.Completed, is WearableEvent.Failed -> {
                    deviceMetadataHandle = null
                    session.close()
                    if (!reported) {
                        if (activityInForeground) deviceStatusRefresh.probeFinished(emptyList())
                        else deviceStatusRefresh.stopped()
                    }
                }
                else -> Unit
            }
        } }
        deviceMetadataHandle = session.refreshMetadata(events)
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
            if (granted && ::deviceStatusRefresh.isInitialized) deviceStatusRefresh.manual()
        }
        if (requestCode == 12 && ::status.isInitialized) {
            val granted = grantResults.isNotEmpty() && grantResults.all {
                it == PackageManager.PERMISSION_GRANTED
            }
            status.text = getString(if (granted) R.string.main_sync_perm_granted else R.string.main_sync_perm_denied)
            if (granted && activityInForeground) {
                val restartPending = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
                    .getBoolean(CirqaContinuousRecordingService.KEY_LIVE_RESTART_AFTER_HISTORY, false)
                if (restartPending) resumeRecordingAfterHistoryTransport(recordingWasPaused = true)
                else maybeStartAutomaticHistoricalSync(verifyBondedTarget = true)
            }
            else if (!granted) historicalSyncStatusView?.setText(R.string.main_live_first_permission_needed)
        }
        if (requestCode == 15) {
            cirqaPairingPhase = if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
                CirqaPairingFlow.Phase.INSTRUCTIONS else CirqaPairingFlow.Phase.PERMISSION_REQUIRED
            if (::adapter.isInitialized) refreshCirqaCard()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        if (ExplicitAppExit.isRequested(this)) return
        if (!ensurePermissions()) return
        if (!adapter.isEnabled) { status.text = getString(R.string.main_bt_off_msg); return }
        if (scanning) return
        val result = passiveScanController.start {
            devices.removeAllViews(); found.clear(); deviceRows.clear(); diagnosticRows.clear()
            pairingCandidates.clear()
            cirqaScanEvidence.reset()
            passiveRssiTracker.reset()
            cirqaEvidenceView.text = cirqaScanEvidence.summary()
            cirqaScanMatch = false
            refreshCirqaCard()
        }
        when (result) {
            PassiveBleScanController.StartResult.STARTED -> status.text = getString(R.string.main_scan_running)
            PassiveBleScanController.StartResult.ALREADY_SCANNING,
            PassiveBleScanController.StartResult.CLOSED -> Unit
            PassiveBleScanController.StartResult.SCANNER_UNAVAILABLE ->
                status.text = "BLE-Scanner nicht verfügbar"
            PassiveBleScanController.StartResult.PERMISSION_DENIED ->
                status.text = "Bluetooth-Berechtigung fehlt"
            PassiveBleScanController.StartResult.NOT_READY ->
                status.text = "Bluetooth-Scanner momentan nicht bereit"
        }
    }

    private fun stopScan() = passiveScanController.stop()

    @SuppressLint("MissingPermission")
    private fun startInAppPairing() {
        val permissionGranted = Build.VERSION.SDK_INT < 31 ||
            ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!permissionGranted) {
            cirqaPairingPhase = CirqaPairingFlow.Phase.PERMISSION_REQUIRED
            refreshCirqaCard()
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 15)
            return
        }
        try {
            val candidate = adapter.bondedDevices.orEmpty().firstOrNull { it.name?.contains("CIRQA", true) == true }
            cirqaPairingPhase = CirqaPairingFlow.request(permissionGranted, adapter.isEnabled, candidate != null)
            when (cirqaPairingPhase) {
                CirqaPairingFlow.Phase.PERMISSION_REQUIRED,
                CirqaPairingFlow.Phase.BLUETOOTH_REQUIRED -> {
                    refreshCirqaCard()
                    return
                }
                CirqaPairingFlow.Phase.ALREADY_BONDED -> {
                    pairingTargetAddress = candidate?.address
                    cirqaBondAddress = candidate?.address
                    refreshCirqaCard()
                    verifyGarminProtocol()
                    return
                }
                else -> Unit
            }
            val candidates = pairingCandidates.mapNotNull { address -> runCatching { adapter.getRemoteDevice(address) }.getOrNull() }
            if (candidates.isEmpty()) {
                cirqaPairingPhase = CirqaPairingFlow.Phase.SCANNING
                refreshCirqaCard()
                startScan()
                return
            }
            val labels = candidates.map { device ->
                val detail = diagnosticRows[device.address]?.lineSequence()?.firstOrNull().orEmpty()
                device.name?.takeIf { it.isNotBlank() }?.let { "$it — $detail" } ?: detail.ifBlank { getString(R.string.dev_pair_candidate) }
            }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.dev_pair_choose)
                .setItems(labels.toTypedArray()) { _, index -> requestBond(candidates[index]) }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        } catch (_: SecurityException) {
            cirqaPairingPhase = CirqaPairingFlow.Phase.PERMISSION_REQUIRED
            refreshCirqaCard()
        } catch (_: IllegalArgumentException) {
            cirqaPairingPhase = CirqaPairingFlow.Phase.STALE_DEVICE
            refreshCirqaCard()
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestBond(device: BluetoothDevice) {
        pairingTargetAddress = device.address
        cirqaBondAddress = device.address
        val bondState = when (device.bondState) {
            BluetoothDevice.BOND_BONDED -> CirqaPairingFlow.BondState.BONDED
            BluetoothDevice.BOND_BONDING -> CirqaPairingFlow.BondState.BONDING
            else -> CirqaPairingFlow.BondState.NONE
        }
        cirqaPairingPhase = CirqaPairingFlow.bondRequestStarted(bondState)
        refreshCirqaCard()
        try {
            if (bondState != CirqaPairingFlow.BondState.BONDED) {
                val owner = Any()
                if (!CirqaBleSessionGate.acquire(owner,
                        de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.PAIRING)) {
                    cirqaPairingPhase = CirqaPairingFlow.Phase.START_FAILED
                    refreshCirqaCard()
                    return
                }
                pairingTransportOwner = owner
                val timeout = Runnable {
                    if (pairingTransportOwner === owner) {
                        releasePairingTransportOwner(owner)
                        if (!destroyed && !cirqaPairingPhase.androidBondEstablished) {
                            pairingTargetAddress = null
                            cirqaPairingPhase = CirqaPairingFlow.Phase.START_FAILED
                            refreshCirqaCard()
                        }
                    }
                }
                pairingTransportTimeout = timeout
                handler.postDelayed(timeout, PAIRING_TRANSPORT_TIMEOUT_MS)
            }
            if (bondState == CirqaPairingFlow.BondState.NONE && !device.createBond()) {
                releasePairingTransportOwner()
                cirqaPairingPhase = CirqaPairingFlow.Phase.START_FAILED
                refreshCirqaCard()
            }
        } catch (_: SecurityException) {
            releasePairingTransportOwner()
            cirqaPairingPhase = CirqaPairingFlow.Phase.PERMISSION_REQUIRED
            refreshCirqaCard()
        } catch (_: IllegalArgumentException) {
            releasePairingTransportOwner()
            cirqaPairingPhase = CirqaPairingFlow.Phase.STALE_DEVICE
            refreshCirqaCard()
        }
    }

    private fun releasePairingTransportOwner(expected: Any? = pairingTransportOwner) {
        if (expected == null || pairingTransportOwner !== expected) return
        pairingTransportOwner = null
        pairingTransportTimeout?.let(handler::removeCallbacks)
        pairingTransportTimeout = null
        CirqaBleSessionGate.release(expected)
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
        } else if (!adapter.isEnabled) {
            // Checked first: with Bluetooth off Android reports no bonded devices at all.
            CirqaConnectionHistory.State.BLUETOOTH_OFF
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
        val message = CirqaConnectionCardTextBuilder(this).build(
            bonded = cirqaBondAddress != null,
            scanMatch = cirqaScanMatch,
            gattState = cirqaGattState,
            linkStatus = link.label
        )
        if (cirqaCard.text.toString() != message) cirqaCard.text = message
        deviceOverviewRef?.setPairingAction(
            visible = state == CirqaConnectionHistory.State.NOT_PAIRED || state == CirqaConnectionHistory.State.PERMISSION_DENIED ||
                CirqaPairingFlow.keepsWizardVisible(cirqaPairingPhase),
            status = getString(when (cirqaPairingPhase) {
                CirqaPairingFlow.Phase.INSTRUCTIONS -> R.string.dev_pair_instructions
                CirqaPairingFlow.Phase.PERMISSION_REQUIRED -> R.string.dev_pair_permission
                CirqaPairingFlow.Phase.BLUETOOTH_REQUIRED -> R.string.dev_pair_enable_bluetooth
                CirqaPairingFlow.Phase.ALREADY_BONDED -> R.string.dev_pair_already_bonded
                CirqaPairingFlow.Phase.SCANNING -> R.string.dev_pair_scanning
                CirqaPairingFlow.Phase.SCAN_EMPTY -> R.string.dev_pair_scan_empty
                CirqaPairingFlow.Phase.SCAN_READY -> R.string.dev_pair_scan_ready
                CirqaPairingFlow.Phase.ANDROID_PROMPT -> R.string.dev_pair_android_prompt
                CirqaPairingFlow.Phase.BONDING -> R.string.dev_pair_bonding
                CirqaPairingFlow.Phase.BONDED -> R.string.dev_pair_bonded
                CirqaPairingFlow.Phase.CANCELLED -> R.string.dev_pair_cancelled
                CirqaPairingFlow.Phase.START_FAILED -> R.string.dev_pair_start_failed
                CirqaPairingFlow.Phase.STALE_DEVICE -> R.string.dev_pair_stale
                CirqaPairingFlow.Phase.VERIFYING -> R.string.dev_pair_verifying
                CirqaPairingFlow.Phase.GARMIN_VERIFIED -> R.string.dev_pair_garmin_verified
                CirqaPairingFlow.Phase.GARMIN_UNVERIFIED -> R.string.dev_pair_garmin_unverified
                CirqaPairingFlow.Phase.VERIFY_BUSY -> R.string.dev_pair_verify_busy
            }),
            onRequest = ::startInAppPairing,
        )
        return state
    }



    /** Weight quick edit (#118): storage and profile refresh stay owned by the Activity. */
    private fun showQuickWeight(onSaved: () -> Unit) {
        val preferences = getSharedPreferences(SpO2DisplaySettings.STORE, MODE_PRIVATE)
        QuickWeightDialogBuilder(
            context = this,
            initialValue = preferences.getString("weight_kg", "").orEmpty(),
            onSave = { value ->
                // Stored with one decimal and a dot, like the settings field.
                preferences.edit().putString(
                    "weight_kg",
                    String.format(java.util.Locale.ROOT, "%.1f", value).removeSuffix(".0"),
                ).apply()
                onSaved()
            },
        ).show()
    }

    private fun showBmiInfo(bmi: Bmi.Assessment) {
        val text = buildString {
            append(getString(R.string.bmi_info_body))
            bmi.note?.let { append("\n\n").append(getString(R.string.bmi_info_note, DomainText.tr(this@MainActivity, it))) }
        }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.bmi_info_title).setMessage(text)
            .setPositiveButton(R.string.action_close, null).show()
    }

    private fun confirmExplicitExit() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("App vollständig beenden")
            .setMessage("Alle Bluetooth-Verbindungen, Aufzeichnungen, Hintergrundüberwachung und Standortaufzeichnungen werden beendet. Erst beim nächsten Öffnen der App dürfen sie wieder starten.")
            .setNegativeButton("Abbrechen", null)
            .setPositiveButton("Beenden") { _, _ -> performExplicitExit() }
            .show()
    }

    private fun performExplicitExit() {
        if (!ExplicitAppExit.request(this)) {
            Toast.makeText(this, "Beenden fehlgeschlagen: Sperre konnte nicht gespeichert werden.", Toast.LENGTH_LONG).show()
            return
        }
        // Block new starts before stopping the asynchronous BLE and location services.
        pausedRetryPending = false
        stopDashboardPolling()
        if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.stopped()
        chargingResumeStartedAtMs = 0L
        handler.removeCallbacksAndMessages(null)
        if (::passiveScanController.isInitialized) passiveScanController.stop()
        historicalDownloadHandle?.cancel("Download abgebrochen: App vollständig beendet.")
        historicalDownloadHandle = null
        pendingHistoryReservation?.let(::releaseHistoryReservation)
        deviceMetadataHandle?.cancel("App exit")
        deviceMetadataHandle = null
        try {
            startService(Intent(this, CirqaContinuousRecordingService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_EXIT))
        } catch (_: Exception) { /* Services also check the durable exit gate. */ }
        try {
            startService(Intent(this, de.pulselibre.positiontracking.PositionTrackingService::class.java)
                .setAction(de.pulselibre.positiontracking.PositionTrackingService.ACTION_STOP))
        } catch (_: Exception) { }
        finishAffinity()
    }

    override fun onDestroy() {
        pairingVerification?.close()
        pairingVerification = null
        pairingVerificationPending = false
        releasePairingTransportOwner()
        try {
            unregisterReceiver(bondStateReceiver)
            unregisterReceiver(bluetoothStateReceiver)
        } catch (_: IllegalArgumentException) {
            // The receiver may already have been unregistered during teardown.
        }
        if (restoreNoticeOnly) { handler.removeCallbacksAndMessages(null); dashboardWorker.shutdownNow(); super.onDestroy(); return }
        if (::deviceStatusRefresh.isInitialized) deviceStatusRefresh.stopped()
        chargingResumeStartedAtMs = 0L
        handler.removeCallbacks(chargingResumeTick)
        // #803/9: removeCallbacksAndMessages below drops a pending short retry; the paused recording must not stay off
        if (pausedRetryPending && !ExplicitAppExit.isRequested(this)) { pausedRetryPending = false; try { restartRecordingAfterSync() } catch (_: Exception) {} }
        liveRecordingHandover?.cancelAndDefer()
        liveRecordingHandover = null
        dashboardWorker.shutdownNow()
        stopDashboardPolling()
        try {
            pollDatabase.close()
        } catch (_: Exception) {
            // Activity teardown is best effort; the database may already be closed.
        }
        dashboardRefresh = null
        connectionIndicatorRefresh = null
        headerStatusController = null
        destroyed = true
        headerDownloadStatus?.show(HistorySyncProgress.IDLE)
        headerDownloadStatus = null
        historyDownloadHeaderController.resetHeader()
        handler.removeCallbacksAndMessages(null)
        if (::passiveScanController.isInitialized) passiveScanController.close()
        // End a running download through its regular terminal path: report "incomplete", release the partial file,
        // close GATT; recordHistoricalSyncResult still persists the report although this screen is gone.
        historicalDownloadHandle?.cancel("Download abgebrochen: Ansicht geschlossen.") // German diagnostic report, like all sync reports
        historicalDownloadHandle = null
        pendingHistoryReservation?.let(::releaseHistoryReservation)
        deviceMetadataHandle?.cancel("Activity destroyed")
        deviceMetadataHandle = null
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
        if (BleAdvertisementIdentity.isGarminHint(label ?: record?.deviceName, companyIds, services)) pairingCandidates.add(address)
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
        val item = DeviceScanRowBuilder(this, AppPalette.of(this), ::dp).build(details)
        deviceRows[address] = item
        devices.addView(item, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }
}

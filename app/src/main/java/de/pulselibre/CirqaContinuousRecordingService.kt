package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import de.pulselibre.wearable.cirqa.CirqaWearableProfile

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.pm.PackageManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.UUID

/**
 * Foreground BLE lifecycle for Connect-style overview metrics, the activity watcher, and the explicitly user-started
 * full recorder. Historical FIT downloads use their separate bounded sync flow.
 */
open class CirqaContinuousRecordingService : Service() {
    companion object {
        const val ACTION_START = "de.pulslibre.START_OVERNIGHT"
        const val ACTION_ACTIVITY_WATCH = "de.pulslibre.ACTIVITY_WATCH"
        const val ACTION_VISIBLE_REALTIME = "de.pulslibre.VISIBLE_REALTIME"
        /** #791: end the running band activity over the recorder's channel (user-confirmed in the app). */
        const val ACTION_END_ACTIVITY = "de.pulslibre.END_BAND_ACTIVITY"
        const val ACTION_STOP = "de.pulslibre.STOP_OVERNIGHT"
        const val ACTION_EXIT = "de.pulslibre.EXPLICIT_APP_EXIT"
        const val PREFS = "cirqa_recorder_state"
        const val KEY_RUNNING = "running"
        const val KEY_ACTIVITY_WATCH = "activity_watch"
        const val KEY_VISIBLE_REALTIME = "visible_realtime"
        const val KEY_STOP_REQUESTED = "stop_requested"
        /** Set while a history download has paused the recording; cleared as soon as the recording runs again. */
        const val KEY_RESUME_AFTER_SYNC = "resume_after_sync"
        /** Durable handover marker: a history transport paused collection and live must restart after it releases BLE. */
        const val KEY_LIVE_RESTART_AFTER_HISTORY = "live_restart_after_history"
        /** #1049: set only by a stop the user chose (device tab, notification); cleared by the next full START. */
        const val KEY_USER_STOPPED = "user_stopped"
        /** #1049: marks an [ACTION_STOP] intent as the user's own choice (not an automatic mode change). */
        const val EXTRA_USER_STOP = "de.pulselibre.extra.USER_STOP"
        /** Set only by the explicit recorder Start confirmation; auto/resume/mode paths must omit it. */
        const val EXTRA_EXPLICIT_USER_START = "de.pulselibre.extra.EXPLICIT_USER_START"

        /**
         * #1049: session_end reason of an ACTION_STOP. Every stop was logged as "user_stop", also the pause of a history
         * sync, which made sync pauses look like manual stops in the event log.
         */
        fun stopReason(userStop: Boolean, syncPause: Boolean): String = when {
            userStop -> "user_stop"
            syncPause -> "sync_pause"
            else -> "stop"
        }
        /** #1049: the user wants the full recording; set by every full START, cleared only by a user stop. Survives reboots. */
        const val KEY_FULL_WANTED = "full_recording_wanted"
        const val KEY_LAST_READING_MS = "last_reading_ms"
        const val KEY_RECORDING_GENERATION = "recording_generation"
        /** Monotonic markers used by the foreground live-first scheduler across Activity recreation. */
        const val KEY_LAST_READING_ELAPSED_MS = "last_reading_elapsed_ms"
        const val KEY_LIVE_ATTEMPT_STARTED_ELAPSED_MS = "live_attempt_started_elapsed_ms"
        const val KEY_HEARTBEAT_MS = "heartbeat_ms"
        private const val QUEUE_DIAGNOSTICS_INTERVAL_MS = 15_000L
        private const val CHANNEL = "cirqa_collection"
        private const val ID = 1401

        /** Test seam (instrumentation only; null in production): replaces the real band connection. */
        @Volatile internal var linkFactory: ((Context) -> RecorderLink)? = null
        /** Test seam: shortened stall window; production uses [RecorderStall.STALL_AFTER_MS]. */
        @Volatile internal var stallAfterMs: Long = RecorderStall.STALL_AFTER_MS
        /** Test seam: heartbeat period; production uses [RecorderStatus.HEARTBEAT_INTERVAL_MS]. */
        @Volatile internal var heartbeatIntervalMs: Long = RecorderStatus.HEARTBEAT_INTERVAL_MS
        /** Test seam for deterministic queue pressure/drain tests; production uses the default bounded queue. */
        @Volatile internal var writerQueueFactory: (() -> BoundedLiveWriteQueue)? = null
        /** Test seam for deterministic persistence failures; production always uses the SQLite-backed log. */
        @Volatile internal var logFactory: ((Context) -> CirqaLocalLog)? = null
        /** Test observation of the service-owned R1 line store; never replaces it. */
        @Volatile internal var recorderLineStoreObserverForTest: ((CirqaDatabaseEventLineStore) -> Unit)? = null
        /** Narrow test seam for injecting a failing close handle; production uses [CirqaDatabaseEventLineStore]. */
        @Volatile internal var recorderStoreFactoryForTest: ((Context) -> CirqaDatabaseEventLineStore)? = null
        /** Test seam to synchronize a storage-fault post with a blocked service-main mode-change sequence. */
        @Volatile internal var storageFaultPostedForTest: (() -> Unit)? = null
        /** Test seam for start fail-closed paths (lease/store/session marker), production leaves this null. */
        @Volatile internal var startRejectedForTest: ((String) -> Unit)? = null
        /** Narrow test seam to make the terminal diagnostics finish fail; production leaves this null. */
        @Volatile internal var diagnosticsFinishFailureForTest: (() -> Unit)? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    /**
     * #773: every log write opens SQLite and may wait for another connection's lock (S10 28.11.: ANR, main thread in
     * the busy handler). The bounded queue serializes writes; storage failures and backpressure stop collection on main.
     */
    private var writer = writerQueueFactory?.invoke() ?: BoundedLiveWriteQueue()
    /** Queue sampling and preference serialization stay off both the GATT/main thread and the writer executor. */
    private val diagnosticSampler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "recorder-diagnostics").apply { isDaemon = true }
    }
    private val recorderWritePhases = RecorderWritePhaseTracker()
    private var diagnosticSampleTask: ScheduledFuture<*>? = null
    @Volatile private var diagnosticsGeneration: String? = null
    @Volatile private var diagnosticsQueue: BoundedLiveWriteQueue? = null
    @Volatile private var diagnosticsGenerationStartedAtElapsedMs: Long = 0L
    @Volatile private var generationHadStorageFault = false
    private var writerLease: RestoreQuiescenceGate.WriterLease? = null
    private var writerDrainScheduled = false

    private val storageStopPosted = AtomicBoolean(false)
    @Volatile private var stopPending = false
    @Volatile private var destroyed = false

    private fun write(type: String, fields: Map<String, Any?> = emptyMap()) {
        if (activityWatchOnly && type != "band_activity") return
        val l = log
        val activeWriter = writer
        val diagnosticReference = if (RecorderPersistenceReferenceTracker.isEnabled) {
            RecorderPersistenceReferenceTracker.beginTask(recordingGeneration, "event")
        } else null
        val result = activeWriter.submit(onComplete = { completion ->
            if (diagnosticReference != null) {
                RecorderPersistenceReferenceTracker.completeTask(
                    diagnosticReference, completion, l.lastFailureCode,
                )
            }
            recorderWritePhases.enter(RecorderWritePhase.COMPLETION_CALLBACK)
            try {
                if (completion != LiveWriteTaskResult.PERSISTED) {
                    reportStorageFault(storageFaultReason(), storageFailureCause(completion, l), droppedReadings = 0)
                }
            } finally {
                recorderWritePhases.finishPhase()
            }
        }) {
            activeWriter.beginStoreCall()
            try {
                val persisted = RecorderPersistenceReferenceTracker.withTaskReference(diagnosticReference) {
                    if (diagnosticReference != null) RecorderPersistenceReferenceTracker.markWriting(diagnosticReference)
                    l.append(type, fields)
                }
                if (persisted) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
            } finally {
                activeWriter.endStoreCall()
            }
        }
        if (diagnosticReference != null) {
            if (result.accepted) {
                RecorderPersistenceReferenceTracker.markAdmitted(diagnosticReference)
            } else if (!result.completionReported) {
                RecorderPersistenceReferenceTracker.markAdmissionRejected(
                    diagnosticReference,
                    result.admissionRejection?.name ?: if (result.executorRejected) "EXECUTOR_REJECTED" else "REJECTED",
                )
            }
        }
        if (!result.accepted && !result.completionReported) {
            reportStorageFault(
                storageFaultReason(),
                admissionFailureCause(result),
                droppedReadings = 0,
                queueDepthAtFailure = result.inFlightAtRejection,
                queueCapacity = result.capacityAtRejection,
            )
        }
    }

    private fun recordRecorderSamplerOperation(
        generation: String,
        operation: RecorderSamplerOperation,
        success: Boolean,
        errorCategory: RecorderSamplerErrorCategory? = null,
    ) {
        try {
            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                generation, operation, success, errorCategory,
            )
        } catch (_: Exception) {
            // Status reporting is diagnostic only and must never affect recorder lifecycle or writes.
        }
    }

    private fun beginRecorderDiagnosticsGeneration(generation: String) {
        val queue = writer
        val startedAtElapsedMs = diagnosticsGenerationStartedAtElapsedMs
        diagnosticsGeneration = generation
        diagnosticsQueue = queue
        var beginOk = false
        try {
            RecorderLiveQueueDiagnosticsStore.begin(
                this, generation, queue.snapshot(), recorderWritePhases.snapshot(),
                generationStartedAtElapsedMs = startedAtElapsedMs,
            )
            beginOk = true
        } catch (_: Exception) {
            // Diagnostic availability must not affect starting a recorder generation. A later successful
            // sampler publish recovers the missing current generation; old readers/processes stay fenced.
        }
        recordRecorderSamplerOperation(
            generation, RecorderSamplerOperation.BEGIN, beginOk,
            if (beginOk) null else RecorderSamplerErrorCategory.BEGIN_FAILED,
        )
        diagnosticSampleTask?.cancel(false)
        diagnosticSampleTask = try {
            diagnosticSampler.scheduleAtFixedRate({
                if (diagnosticsGeneration != generation) return@scheduleAtFixedRate
                // Queue snapshot and SharedPreferences serialization happen on this dedicated sampler, never on the
                // GATT/main thread and never inside the SQLite WriteGate or store lock.
                try {
                    val published = RecorderLiveQueueDiagnosticsStore.publish(
                        this, generation, queue.snapshot(), recorderWritePhases.snapshot(),
                        generationStartedAtElapsedMs = startedAtElapsedMs,
                    )
                    if (published) {
                        recordRecorderSamplerOperation(generation, RecorderSamplerOperation.PUBLISH, true)
                    } else {
                        recordRecorderSamplerOperation(
                            generation, RecorderSamplerOperation.PUBLISH, false,
                            RecorderSamplerErrorCategory.PUBLISH_DISCARDED,
                        )
                    }
                } catch (_: Exception) {
                    // A missing sample remains unknown; the next sampler tick may recover it, writes continue independently.
                    recordRecorderSamplerOperation(
                        generation, RecorderSamplerOperation.PUBLISH, false, RecorderSamplerErrorCategory.PUBLISH_FAILED,
                    )
                }
            }, RecorderLiveQueueDiagnosticsStore.SAMPLER_INTERVAL_MS,
                RecorderLiveQueueDiagnosticsStore.SAMPLER_INTERVAL_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // A rejected/shut-down scheduler must not prevent recorder start; the visible sampler status records it.
            recordRecorderSamplerOperation(
                generation, RecorderSamplerOperation.SCHEDULE, false, RecorderSamplerErrorCategory.SCHEDULE_FAILED,
            )
            null
        }
        if (diagnosticSampleTask != null) {
            recordRecorderSamplerOperation(generation, RecorderSamplerOperation.SCHEDULE, true)
        }
    }

    private fun stopRecorderDiagnosticsSampling() {
        val generation = diagnosticsGeneration
        val hadTask = diagnosticSampleTask != null
        diagnosticSampleTask?.cancel(false)
        diagnosticSampleTask = null
        if (hadTask && generation != null) {
            recordRecorderSamplerOperation(generation, RecorderSamplerOperation.STOP, true)
        }
    }

    private fun writeReading(
        service: Int,
        reading: GarminRealtime.Reading,
        receivedAtMs: Long,
        receivedElapsedMs: Long,
        updateFreshness: Boolean,
    ) {
        val l = log
        val generation = recordingGeneration
        val activeWriter = writer
        val diagnosticReference = if (RecorderPersistenceReferenceTracker.isEnabled) {
            RecorderPersistenceReferenceTracker.beginTask(generation, "reading")
        } else null
        val result = activeWriter.submit(onComplete = { completion ->
            if (diagnosticReference != null) {
                RecorderPersistenceReferenceTracker.completeTask(
                    diagnosticReference, completion, l.lastFailureCode,
                )
            }
            recorderWritePhases.enter(RecorderWritePhase.COMPLETION_CALLBACK)
            try {
                if (completion == LiveWriteTaskResult.PERSISTED) {
                    if (updateFreshness && recordingGeneration == generation) {
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putLong(KEY_LAST_READING_MS, receivedAtMs)
                            .putLong(KEY_LAST_READING_ELAPSED_MS, receivedElapsedMs)
                            .apply()
                    }
                } else {
                    reportStorageFault(storageFaultReason(), storageFailureCause(completion, l), droppedReadings = 1)
                }
            } finally {
                recorderWritePhases.finishPhase()
            }
        }) {
            activeWriter.beginStoreCall()
            try {
                val persisted = RecorderPersistenceReferenceTracker.withTaskReference(diagnosticReference) {
                    if (diagnosticReference != null) RecorderPersistenceReferenceTracker.markWriting(diagnosticReference)
                    l.reading(service, reading)
                }
                if (persisted) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
            } finally {
                activeWriter.endStoreCall()
            }
        }
        if (diagnosticReference != null) {
            if (result.accepted) {
                RecorderPersistenceReferenceTracker.markAdmitted(diagnosticReference)
            } else if (!result.completionReported) {
                RecorderPersistenceReferenceTracker.markAdmissionRejected(
                    diagnosticReference,
                    result.admissionRejection?.name ?: if (result.executorRejected) "EXECUTOR_REJECTED" else "REJECTED",
                )
            }
        }
        if (!result.accepted && !result.completionReported) {
            reportStorageFault(
                storageFaultReason(),
                admissionFailureCause(result),
                droppedReadings = 1,
                queueDepthAtFailure = result.inFlightAtRejection,
                queueCapacity = result.capacityAtRejection,
            )
        }
    }

    private fun admissionFailureCause(result: BoundedLiveWriteQueue.SubmitResult): String = when (result.admissionRejection) {
        BoundedLiveWriteQueue.AdmissionRejection.QUEUE_FULL -> "queue_capacity_exceeded"
        BoundedLiveWriteQueue.AdmissionRejection.QUEUE_CLOSED -> "queue_closed"
        null -> "queue_rejected"
    }

    private fun storageFaultReason(): String =
        if (stopPending) "storage_drain_failed" else "storage_write_failed"

    private fun storageFailureCause(result: LiveWriteTaskResult, source: CirqaLocalLog): String = when (result) {
        LiveWriteTaskResult.REJECTED -> "executor_rejected"
        LiveWriteTaskResult.FAILED -> "writer_task_exception"
        LiveWriteTaskResult.NOT_PERSISTED -> source.lastFailureCode ?: "append_not_persisted"
        LiveWriteTaskResult.PERSISTED -> "none"
    }

    /**
     * Fault reporting deliberately bypasses the saturated/closing writer. SharedPreferences publishes the fault
     * immediately in-process and persists it asynchronously; failure to save a database row is never represented as
     * a successful event. Rejected reading count is kept separately for the user-visible warning.
     */
    private fun reportStorageFault(
        reason: String,
        cause: String,
        droppedReadings: Int,
        queueDepthAtFailure: Int? = null,
        queueCapacity: Int? = null,
    ) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val failedGeneration = recordingGeneration
        generationHadStorageFault = true
        // This barrier is set before posting cancellable main-thread work. A mode transition can remove handler
        // callbacks while draining the writer, but can no longer erase the recovery decision itself.
        RecorderStorageRecoveryGate.require(prefs)
        RecorderStorageFaultStore.record(
            prefs,
            reason,
            cause,
            failedGeneration,
            droppedReadings,
            queueDepthAtFailure = queueDepthAtFailure,
            queueCapacity = queueCapacity,
            queueDiagnostics = RecorderQueueDiagnostics.from(writer.snapshot()),
        )
        if (storageStopPosted.compareAndSet(false, true)) {
            handler.post {
                // A user may explicitly start a fresh run while this failure notification is queued.
                // Never let an older generation's delayed handler stop that newer run.
                if (recordingGeneration != failedGeneration) return@post
                // A failed accepted write cancels any mode-change restart already waiting on this drain.
                // Recovery is deliberately explicit: acknowledgement alone never restarts collection.
                restartAfterStop = false
                requestedActivityWatchOnly = false
                requestedVisibleRealtimeOnly = false
                prefs.edit {
                    putBoolean(KEY_ACTIVITY_WATCH, false)
                    putBoolean(KEY_VISIBLE_REALTIME, false)
                    putBoolean(KEY_STOP_REQUESTED, true)
                    putBoolean(KEY_FULL_WANTED, false)
                }
                if (running && !stopPending) stopCollection("storage_limit")
            }
            storageFaultPostedForTest?.invoke()
        }
    }
    private var probe: RecorderLink? = null
    private var running = false
    private var activityWatchOnly = false
    private var visibleRealtimeOnly = false
    private var requestedActivityWatchOnly = false
    private var requestedVisibleRealtimeOnly = false
    /** A START that arrived while the previous session was still closing; honoured once the stop completed. */
    private var restartAfterStop = false
    private lateinit var log: CirqaLocalLog
    /** R1: lazy helper owned by this recorder lifecycle, or null while using an injected test log / after close. */
    @Volatile private var ownedLineStore: CirqaDatabaseEventLineStore? = null
    @Volatile private var ownedLogClosed = false
    @Volatile private var storeInitFailure: Throwable? = null
    /** Explicit user recovery may clear the durable gate only after lease/store initialization succeeded. */
    private var pendingExplicitRecovery = false
    /** True only after this service instance persisted the session-start safety marker. */
    @Volatile private var sessionStarted = false
    private var attempts = 0
    /** Attempts since the last reading: drives the backoff, so a long good connection starts again at 2 s. */
    private var attemptsSinceReading = 0
    private var readings = 0
    @Volatile private var recordingGeneration: String? = null
    private val attemptGate = RecorderAttemptGate()
    private var lastReadingFreshnessSubmittedMs = 0L
    private var attemptStartedMs = 0L
    private var lastReadingMs = 0L
    /** Prevent a chain of silent GATT retries from indefinitely extending the bounded live-first no-sample timeout. */
    private var reconnectWindowStartedSinceReading = false
    private var currentToken = 0
    private var waitingForBluetoothJob = false
    private var bluetoothReceiver: BroadcastReceiver? = null

    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(AppLanguageSettings.wrap(newBase))

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            log = createRecorderLog()
        } catch (failure: Throwable) {
            // Keep the service process alive long enough to preserve the persisted recovery gate/diagnostic and
            // let an explicit start retry or fail closed without pretending the store was initialized.
            storeInitFailure = failure
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.svc_channel), NotificationManager.IMPORTANCE_LOW))
        RecordingPausedNotice.cancel(this) // recording runs again, however it was started
    }

    private fun createRecorderLog(): CirqaLocalLog {
        val factory = logFactory
        val created = if (factory != null) {
            ownedLineStore = null
            ownedLogClosed = false
            factory(this)
        } else {
            val store = recorderStoreFactoryForTest?.invoke(this) ?: CirqaDatabaseEventLineStore(this, recorderWritePhases)
            ownedLineStore = store
            ownedLogClosed = false
            recorderLineStoreObserverForTest?.invoke(store)
            CirqaLocalLog(store, recorderWritePhases)
        }
        created.writePhases = recorderWritePhases
        val priorObserver = created.onAppendMetrics
        created.onAppendMetrics = { metrics ->
            try {
                priorObserver?.invoke(metrics)
            } finally {
                writer.recordStoreMetrics(metrics.sqliteCallNs, metrics.busyRetryWaitNs, metrics.busyRetries)
            }
        }
        return created
    }

    /** Called only after the queue drained (or on destroy after shutdown); never releases a helper under an append. */
    @Synchronized
    private fun closeOwnedRecorderStore() {
        val store = ownedLineStore
        if (store != null) {
            // Keep ownership and the closed marker until the physical close has completed; a failed close must never
            // look like a successful shutdown or allow the writer lease to be released.
            try {
                store.close()
            } catch (failure: Throwable) {
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                if (!RecorderStorageRecoveryGate.recordCloseFailure(prefs)) {
                    failure.addSuppressed(IllegalStateException(
                        "recovery diagnostic could not be persisted: ${RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED}"
                    ))
                }
                throw failure
            }
        }
        if (sessionStarted) {
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val generation = recordingGeneration
            val ownsCurrentGeneration = generation == null ||
                prefs.getString(KEY_RECORDING_GENERATION, null) == generation
            if (ownsCurrentGeneration) {
                if (!RecorderStorageRecoveryGate.completeCleanClose(prefs)) {
                    val failure = IllegalStateException("recovery clean-session marker could not be persisted")
                    if (!RecorderStorageRecoveryGate.recordCloseFailure(prefs)) {
                        failure.addSuppressed(IllegalStateException(
                            "recovery diagnostic could not be persisted: ${RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED}"
                        ))
                    }
                    throw failure
                }
            }
            // An old instance must never clear the pre-persisted open-session marker of a newer generation.
            sessionStarted = false
        }
        if (store != null) {
            ownedLineStore = null
            ownedLogClosed = true
        }
    }

    /** A start that failed before recording began keeps any recovery gate and never enters KEY_RUNNING. */
    private fun failClosedAfterStartFailure(reason: String) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        prefs.edit {
            putBoolean(KEY_RUNNING, false)
            putBoolean(KEY_STOP_REQUESTED, true)
            putBoolean(KEY_FULL_WANTED, false)
            putBoolean(KEY_ACTIVITY_WATCH, false)
            putBoolean(KEY_VISIBLE_REALTIME, false)
        }
        writerLease?.release()
        writerLease = null
        startRejectedForTest?.invoke(reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Terminal fail-closed handling after a physical close failure: no lease release and no automatic restart. */
    private fun failClosedAfterCloseFailure(failure: Throwable) {
        pendingExplicitRecovery = false
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        // closeOwnedRecorderStore already attempted durable persistence; keep the in-process decision explicit even
        // if that preferences commit failed.
        if (!RecorderStorageRecoveryGate.recordCloseFailure(prefs)) {
            if (failure.suppressed.isEmpty()) {
                failure.addSuppressed(IllegalStateException(
                    "recovery diagnostic could not be persisted: ${RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED}"
                ))
            }
        }
        restartAfterStop = false
        requestedActivityWatchOnly = false
        requestedVisibleRealtimeOnly = false
        val generation = recordingGeneration
        val ownsCurrentGeneration = generation == null ||
            prefs.getString(KEY_RECORDING_GENERATION, null) == generation
        if (ownsCurrentGeneration) {
            prefs.edit()
                .putBoolean(KEY_RUNNING, false)
                .putBoolean(KEY_STOP_REQUESTED, true)
                .putBoolean(KEY_FULL_WANTED, false)
                .putBoolean(KEY_ACTIVITY_WATCH, false)
                .putBoolean(KEY_VISIBLE_REALTIME, false)
                .apply()
        }
        // Deliberately keep writerLease held: RestoreQuiescenceGate stays fail-closed and no automatic restart occurs.
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed) return START_NOT_STICKY
        if (intent?.action == ACTION_EXIT || ExplicitAppExit.isRequested(this) || PendingRestoreRecovery.isRunning) {
            restartAfterStop = false
            requestedActivityWatchOnly = false
            requestedVisibleRealtimeOnly = false
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().apply {
                putBoolean(KEY_RESUME_AFTER_SYNC, false)
                putBoolean(KEY_LIVE_RESTART_AFTER_HISTORY, false)
                putBoolean(KEY_ACTIVITY_WATCH, false)
                putBoolean(KEY_VISIBLE_REALTIME, false)
                putBoolean(KEY_STOP_REQUESTED, true)
                putBoolean(KEY_RUNNING, false)
                commit()
            }
            stopCollection("explicit_app_exit")
            return START_NOT_STICKY
        }
        if (intent == null) {
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val watchAgain = BackgroundActivityDetection.shouldResumeWatcher(
                backgroundDetection = BackgroundActivityDetection.isEnabled(this),
                serviceWasRunning = prefs.getBoolean(KEY_RUNNING, false),
                stopWasRequested = prefs.getBoolean(KEY_STOP_REQUESTED, false)
            )
            if (!watchAgain) {
                stopSelf()
                return START_NOT_STICKY
            }
            requestedActivityWatchOnly = true
            requestedVisibleRealtimeOnly = false
        }
        if (intent?.action == ACTION_END_ACTIVITY) {
            // #791: user-confirmed end over the live channel; the answer arrives as band states (onBandActivity)
            val ok = probe?.requestEndActivity() == true
            write("end_activity_request", mapOf("sent" to ok))
            return startPolicy()
        }
        if (intent?.action == ACTION_STOP) {
            restartAfterStop = false
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val syncPause = prefs.getBoolean(KEY_RESUME_AFTER_SYNC, false)
            if (!syncPause) {
                prefs.edit {
                    putBoolean(KEY_ACTIVITY_WATCH, false)
                    putBoolean(KEY_VISIBLE_REALTIME, false)
                    putBoolean(KEY_STOP_REQUESTED, true)
                    if (intent.getBooleanExtra(EXTRA_USER_STOP, false)) { putBoolean(KEY_USER_STOPPED, true); putBoolean(KEY_FULL_WANTED, false) }
                }
            }
            stopCollection(stopReason(intent.getBooleanExtra(EXTRA_USER_STOP, false), syncPause))
            return START_NOT_STICKY
        }
        val startAction = intent?.action
        if (intent != null && startAction !in setOf(ACTION_START, ACTION_ACTIVITY_WATCH, ACTION_VISIBLE_REALTIME)) {
            return START_NOT_STICKY
        }
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val recoveryWasRequired = RecorderStorageRecoveryGate.isRequired(prefs)
        val explicitUserStart = intent?.getBooleanExtra(EXTRA_EXPLICIT_USER_START, false) == true &&
            startAction == ACTION_START
        if (!RecorderStorageRecoveryGate.allowsStart(
                recoveryWasRequired,
                explicitUserStart,
            )
        ) {
            // Mode change, sticky restart, boot, export return or other automatic start cannot clear this barrier.
            restartAfterStop = false
            requestedActivityWatchOnly = false
            requestedVisibleRealtimeOnly = false
            prefs.edit {
                putBoolean(KEY_STOP_REQUESTED, true)
                putBoolean(KEY_FULL_WANTED, false)
                putBoolean(KEY_ACTIVITY_WATCH, false)
                putBoolean(KEY_VISIBLE_REALTIME, false)
            }
            if (running && !stopPending) {
                stopCollection("storage_recovery_required")
            } else if (!running && !stopPending) {
                // Satisfy startForegroundService even though this automatic start is rejected.
                try {
                    startForeground(ID, notification(getString(R.string.svc_collecting)))
                } catch (_: Exception) { }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (explicitUserStart && recoveryWasRequired) {
            // This is the only recovery escape hatch; acknowledgement and lifecycle callbacks do not reach here.
            // Do not clear the durable gate here: only startCollection may clear it after acquiring the writer lease
            // and initializing the store. A drain of an existing run keeps the gate until the fresh start succeeds.
            pendingExplicitRecovery = true
            storageStopPosted.set(false)
            requestedActivityWatchOnly = false
            requestedVisibleRealtimeOnly = false
            prefs.edit {
                putBoolean(KEY_ACTIVITY_WATCH, false)
                putBoolean(KEY_VISIBLE_REALTIME, false)
                putBoolean(KEY_STOP_REQUESTED, false)
                putBoolean(KEY_USER_STOPPED, false)
                putBoolean(KEY_FULL_WANTED, true)
            }
            // If an old run still exists, first drain it and then create a fresh generation. Never
            // reinterpret a partially failed writer generation as recovered in place.
            if (running || stopPending) {
                restartAfterStop = true
                if (running) stopCollection("explicit_storage_recovery")
                return START_NOT_STICKY
            }
        }
        if (RestoreQuiescenceGate.isExclusive()) {
            pendingExplicitRecovery = false
            restartAfterStop = false
            startRejectedForTest?.invoke("restore_exclusive")
            if (running) stopCollection("restore_in_progress") else {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit { putBoolean(KEY_RUNNING, false) }
                try {
                    startForeground(ID, notification(getString(R.string.svc_collecting)))
                } catch (_: Exception) { }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (intent == null) {
            requestedActivityWatchOnly = true
            requestedVisibleRealtimeOnly = false
            getSharedPreferences(PREFS, MODE_PRIVATE).edit {
                putBoolean(KEY_ACTIVITY_WATCH, true)
                putBoolean(KEY_VISIBLE_REALTIME, false)
                putBoolean(KEY_STOP_REQUESTED, false)
            }
        } else {
            val action = startAction ?: return START_NOT_STICKY
            if (action != ACTION_START && action != ACTION_ACTIVITY_WATCH &&
                action != ACTION_VISIBLE_REALTIME) return START_NOT_STICKY
            requestedActivityWatchOnly = action == ACTION_ACTIVITY_WATCH
            requestedVisibleRealtimeOnly = action == ACTION_VISIBLE_REALTIME
            getSharedPreferences(PREFS, MODE_PRIVATE).edit {
                putBoolean(KEY_ACTIVITY_WATCH, requestedActivityWatchOnly)
                putBoolean(KEY_VISIBLE_REALTIME, requestedVisibleRealtimeOnly)
                putBoolean(KEY_STOP_REQUESTED, false)
                if (action == ACTION_START) { putBoolean(KEY_USER_STOPPED, false); putBoolean(KEY_FULL_WANTED, true) }
            }
        }
        // Android requires startForeground() after every startForegroundService(), also when this START is a
        // duplicate or arrives while a stop is still draining (S10 28.11.2026: crash after a sync restarted the
        // recording during the pause stop -> ForegroundServiceDidNotStartInTimeException).
        val notification = notification(getString(when {
            requestedActivityWatchOnly -> R.string.svc_activity_watch
            requestedVisibleRealtimeOnly -> R.string.svc_realtime_visible
            else -> R.string.svc_collecting
        }))
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else startForeground(ID, notification)
        } catch (_: Exception) {
            if (!running && !stopPending) {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit { putBoolean(KEY_RUNNING, false) }
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (running && activityWatchOnly == requestedActivityWatchOnly &&
            visibleRealtimeOnly == requestedVisibleRealtimeOnly) return startPolicy()
        if (running) {
            restartAfterStop = true
            stopCollection("mode_change")
            return startPolicy()
        }
        if (stopPending) { restartAfterStop = true; return startPolicy() }
        return startCollection()
    }

    private fun startPolicy(): Int =
        if (requestedActivityWatchOnly || requestedVisibleRealtimeOnly) START_STICKY else START_NOT_STICKY

    private fun startCollection(): Int {
        if (destroyed) return START_NOT_STICKY
        if (ExplicitAppExit.isRequested(this)) {
            restartAfterStop = false
            stopCollection("explicit_app_exit")
            return START_NOT_STICKY
        }
        if (writerLease == null) {
            writerLease = RestoreQuiescenceGate.beginWriter()
            if (writerLease == null) {
                // Failed lease takeover during explicit recovery must leave gate + diagnostic untouched.
                pendingExplicitRecovery = false
                getSharedPreferences(PREFS, MODE_PRIVATE).edit {
                    putBoolean(KEY_RUNNING, false)
                    putBoolean(KEY_STOP_REQUESTED, true)
                }
                startRejectedForTest?.invoke("lease_unavailable")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        val bluetooth = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (linkFactory == null && (bluetooth == null || !bluetooth.isEnabled)) {
            pendingExplicitRecovery = false
            updateNotification(getString(R.string.svc_bt_off))
            getSharedPreferences(PREFS, MODE_PRIVATE).edit { putBoolean(KEY_RUNNING, false) }
            writerLease?.release(); writerLease = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (storeInitFailure != null || ownedLogClosed) {
            try {
                log = createRecorderLog()
                storeInitFailure = null
            } catch (failure: Throwable) {
                pendingExplicitRecovery = false
                RecorderStorageRecoveryGate.recordStoreInitFailure(getSharedPreferences(PREFS, MODE_PRIVATE))
                failClosedAfterStartFailure("store_init_failed")
                return START_NOT_STICKY
            }
        }
        val pref = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (!RecorderStorageRecoveryGate.beginSession(pref, clearRecoveryGate = pendingExplicitRecovery)) {
            pendingExplicitRecovery = false
            failClosedAfterStartFailure("session_state_not_durable")
            return START_NOT_STICKY
        }
        pendingExplicitRecovery = false
        sessionStarted = true
        running = true
        recorderWritePhases.reset()
        recordingGeneration = UUID.randomUUID().toString()
        diagnosticsGenerationStartedAtElapsedMs = android.os.SystemClock.elapsedRealtime()
        generationHadStorageFault = false
        RecorderPersistenceReferenceTracker.onGenerationStarted(recordingGeneration)
        recordingGeneration?.let(::beginRecorderDiagnosticsGeneration)
        activityWatchOnly = requestedActivityWatchOnly
        visibleRealtimeOnly = requestedVisibleRealtimeOnly
        lastReadingMs = 0L
        reconnectWindowStartedSinceReading = false
        getSharedPreferences(PREFS, MODE_PRIVATE).edit {
            putBoolean(KEY_RUNNING, true)
            putString(KEY_RECORDING_GENERATION, recordingGeneration)
            putBoolean(KEY_RESUME_AFTER_SYNC, false)
            putBoolean(KEY_LIVE_RESTART_AFTER_HISTORY, false)
            putLong(KEY_LIVE_ATTEMPT_STARTED_ELAPSED_MS, android.os.SystemClock.elapsedRealtime())
            putLong(KEY_HEARTBEAT_MS, System.currentTimeMillis())
        }
        heartbeat()
        registerBluetoothStateReceiver()
        storageStopPosted.set(false)
        if (!activityWatchOnly && !visibleRealtimeOnly) write("session_start", mapOf("mode" to "continuous_notifications"))
        else updateNotification(getString(if (activityWatchOnly) R.string.svc_activity_watch else R.string.svc_realtime_visible))
        sample()
        return startPolicy()
    }

    /** Main-thread receiver (system broadcast, never exported) so state stays confined like every other callback. */
    private fun registerBluetoothStateReceiver() {
        if (bluetoothReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED || !running) return
                onBluetoothState(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR))
            }
        }
        bluetoothReceiver = receiver
        ContextCompat.registerReceiver(this, receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun unregisterBluetoothStateReceiver() {
        val receiver = bluetoothReceiver ?: return
        bluetoothReceiver = null
        try { unregisterReceiver(receiver) } catch (_: IllegalArgumentException) { /* already gone */ }
    }

    private fun onBluetoothState(state: Int) {
        when (RecorderBluetoothPolicy.actionFor(state)) {
            RecorderBluetoothPolicy.Action.NONE -> Unit
            RecorderBluetoothPolicy.Action.ABANDON_ATTEMPT -> {
                // The framework closed our GATT client without a callback: drop the dead attempt and invalidate every
                // pending callback and reconnect timer of it (new generation), then wait for Bluetooth to return.
                probe?.close()
                probe = null
                attemptGate.start()
                write("bluetooth_state", mapOf("state" to "off"))
                updateNotification(getString(R.string.svc_bt_off))
            }
            RecorderBluetoothPolicy.Action.RESTART_ATTEMPT -> {
                probe?.close()
                probe = null
                write("bluetooth_state", mapOf("state" to "on"))
                sample()
            }
        }
    }

    /** Liveness marker for the UI; stops with the service (a killed process stops writing it). */
    private fun heartbeat() {
        if (!running) return
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putLong(KEY_HEARTBEAT_MS, System.currentTimeMillis()).apply()
        recycleIfStalled()
        handler.postDelayed({ heartbeat() }, heartbeatIntervalMs)
    }

    /** #25: connection open but no reading for [RecorderStall.STALL_AFTER_MS]: recycle our own connection via the bounded reconnect. */
    private fun recycleIfStalled() {
        val current = probe ?: return
        val now = System.currentTimeMillis()
        if (!RecorderStall.isStalled(attemptStartedMs, lastReadingMs, now, stallAfterMs)) return
        val reconnectToken = attemptGate.finish(currentToken, current) ?: return
        probe = null
        write("stall_detected", mapOf("attempt" to attempts, "silent_ms" to now - maxOf(attemptStartedMs, lastReadingMs)))
        current.close()
        scheduleReconnect(reconnectToken, "stall")
    }

    @SuppressLint("MissingPermission")
    private fun sample() {
        if (!running || ExplicitAppExit.isRequested(this)) return
        if (waitingForBluetoothJob) return
        if (!CirqaBleSessionGate.isAvailable()) {
            waitingForBluetoothJob = true
            write("live_waiting_for_bluetooth_job", emptyMap())
            CirqaBleSessionGate.whenAvailable {
                handler.post {
                    waitingForBluetoothJob = false
                    if (running && !stopPending && !ExplicitAppExit.isRequested(this)) sample()
                }
            }
            return
        }
        attempts++
        attemptsSinceReading++
        val token = attemptGate.start()
        currentToken = token
        attemptStartedMs = System.currentTimeMillis()
        // Reset the throttle for every connection attempt, so its first valid reading is persisted immediately.
        lastReadingFreshnessSubmittedMs = 0L
        val attemptNumber = attempts
        write("attempt_start", mapOf("number" to attemptNumber))
        val factory = linkFactory
        val current: RecorderLink = if (factory != null) factory(this) else {
            val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
            if (adapter == null || !adapter.isEnabled) {
                scheduleReconnect(token, "bluetooth_off")
                return
            }
            val session = WearableAdapters.openCanonicalSession(
                this,
                de.pulselibre.wearable.core.WearableIdentity(CirqaWearableProfile.IDENTITY_ID),
            ) ?: error("No wearable adapter is registered")
            CirqaRecorderLink(session).also { link ->
                link.onBandActivity = { code ->
                    handler.post {
                        if (attemptGate.accepts(token, link)) {
                            val prefs = getSharedPreferences(BandActivityStore.PREFS, MODE_PRIVATE)
                            val changed = BandActivityStore.code(prefs) != code
                            BandActivityStore.recordCode(prefs, code, System.currentTimeMillis())
                            if (changed) write("band_activity", mapOf("code" to code))
                            PositionTrackFollow.follow(this, BandActivityStore.isActive(prefs, System.currentTimeMillis()))
                        }
                    }
                }
            }
        }
        probe = current
        check(attemptGate.attach(token, current))
        // GATT callbacks can arrive on binder threads. Serialize all service state
        // changes onto the main looper and reject stale callbacks by generation
        // AND probe ownership, including callbacks queued before a stop/reconnect.
        // #791: activity state from the recorder's own subscription -> same store the UI and position track use
        current.onReading = { service, reading ->
            handler.post {
                if (attemptGate.accepts(token, current)) {
                    readings++
                    attemptsSinceReading = 0
                    val nowMs = System.currentTimeMillis()
                    val nowElapsedMs = android.os.SystemClock.elapsedRealtime()
                    lastReadingMs = nowMs
                    reconnectWindowStartedSinceReading = false
                    val updateFreshness = nowMs - lastReadingFreshnessSubmittedMs >= 5_000L
                    if (updateFreshness) lastReadingFreshnessSubmittedMs = nowMs
                    writeReading(service, reading, nowMs, nowElapsedMs, updateFreshness)
                    // S25 11.12.2026: one post per reading = 100,874 notification posts in a day (top battery user).
                    if (ReadingNotificationThrottle.due(readings, lastReadingNotifiedMs, nowMs)) {
                        lastReadingNotifiedMs = nowMs
                        updateNotification(getString(R.string.svc_received, readings))
                    }
                }
            }
        }
        // Only the first terminal callback for this exact probe may end an attempt.
        // Nonterminal "Verbinde" notifications do not consume the attempt.
        val start: ((String) -> Unit) -> Unit = when {
            activityWatchOnly -> current::startActivityWatcher
            visibleRealtimeOnly -> current::startVisibleRealtime
            else -> current::startContinuousAllMetrics
        }
        start { result ->
            handler.post {
                if (attemptGate.accepts(token, current)) {
                    if (result.startsWith("ML-Test: Verbinde")) {
                        updateNotification(getString(R.string.svc_connecting))
                    } else {
                        // Consume this attempt before any side effects or retry.
                        val reconnectToken = attemptGate.finish(token, current)
                            ?: return@post
                        probe = null
                        write("attempt", mapOf("number" to attemptNumber, "result" to result.take(600)))
                        scheduleReconnect(reconnectToken, "connection_ended")
                    }
                }
            }
        }
    }

    private fun scheduleReconnect(token: Int, reason: String) {
        if (ExplicitAppExit.isRequested(this) || !attemptGate.canRetry(token)) return
        // Start one new live-first opportunity after a stream with real data is lost. Subsequent silent
        // connection retries keep that timestamp, so they cannot postpone the bounded no-sample timeout forever.
        if (lastReadingMs > 0L && !reconnectWindowStartedSinceReading) {
            reconnectWindowStartedSinceReading = true
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putLong(KEY_LIVE_ATTEMPT_STARTED_ELAPSED_MS, android.os.SystemClock.elapsedRealtime()).apply()
        }
        // Bounded backoff: 2, 4, 8, 16, 32, then 60 seconds, counted since the last reading (not since service start).
        val delayMs = RecorderBackoff.delayMs(attemptsSinceReading.coerceAtLeast(1))
        updateNotification(getString(R.string.svc_reconnect, delayMs / 1000))
        write("reconnect_scheduled", mapOf("reason" to reason, "delay_ms" to delayMs))
        handler.postDelayed({
            if (!ExplicitAppExit.isRequested(this) && attemptGate.canRetry(token)) sample()
        }, delayMs)
    }

    private fun stopCollection(reason: String) {
        if (stopPending) return
        if (running && !activityWatchOnly) write("session_end", mapOf("reason" to reason, "attempts" to attempts, "readings" to readings))
        stopPending = true
        running = false
        stopRecorderDiagnosticsSampling()
        attemptGate.stop()
        unregisterBluetoothStateReceiver()
        handler.removeCallbacksAndMessages(null)
        val closingProbe = probe
        probe = null
        if (closingProbe == null) {
            completeStop()
        } else {
            closingProbe.closeWhenQuiescent { handler.post { completeStop() } }
        }
    }

    /** Publish the terminal state after both the link callbacks and the ordered database writer have drained. */
    private fun completeStop() {
        if (writerDrainScheduled) return
        writerDrainScheduled = true
        recorderWritePhases.enterDrainWait()
        writer.shutdown {
            handler.post {
                writerDrainScheduled = false
                publishStopAfterWriterDrain()
            }
        }
    }

    private fun publishStopAfterWriterDrain() {
        // The ordered writer queue is empty now: close the lifecycle-owned helper before restart or lease release.
        try {
            closeOwnedRecorderStore()
        } catch (failure: Throwable) {
            failClosedAfterCloseFailure(failure)
            return
        }
        val generation = recordingGeneration
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val ownsCurrentGeneration = generation == null ||
            prefs.getString(KEY_RECORDING_GENERATION, null) == generation
        if (destroyed) {
            // A destroyed service instance may only finish the already drained local shutdown. It must never
            // restart, create a replacement writer/link, overwrite a newer generation's running marker or fake a
            // clean terminal diagnostics finish over the onDestroy fallback marker.
            diagnosticsGeneration = null
            diagnosticsQueue = null
            pendingExplicitRecovery = false
            restartAfterStop = false
            writerLease?.release()
            writerLease = null
            activityWatchOnly = false
            visibleRealtimeOnly = false
            if (ownsCurrentGeneration) prefs.edit().putBoolean(KEY_RUNNING, false).apply()
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }
        if (generation != null) {
            recorderWritePhases.enterDrained()
            val cleanClose = !generationHadStorageFault
            try {
                diagnosticsFinishFailureForTest?.invoke()
                RecorderLiveQueueDiagnosticsStore.finish(
                    this, generation, writer.snapshot(), cleanClose, recorderWritePhases.snapshot(),
                    generationStartedAtElapsedMs = diagnosticsGenerationStartedAtElapsedMs,
                )
                recordRecorderSamplerOperation(generation, RecorderSamplerOperation.FINISH, true)
            } catch (_: Exception) {
                // Missing terminal diagnostics remain unknown and do not change recorder semantics. Record an explicit
                // unconfirmed fallback immediately so clearing diagnosticsGeneration below cannot lose onDestroy's
                // fallback and no confirmed close is pretended.
                recordRecorderSamplerOperation(
                    generation, RecorderSamplerOperation.FINISH, false, RecorderSamplerErrorCategory.FINISH_FAILED,
                )
                try {
                    RecorderLiveQueueDiagnosticsStore.markTerminalExportFailed(
                        this, generation, writer.snapshot(), recorderWritePhases.snapshot(),
                        generationStartedAtElapsedMs = diagnosticsGenerationStartedAtElapsedMs,
                    )
                } catch (_: Exception) {
                    // Best effort; the terminal state remains unknown/unconfirmed, never completed.
                }
            }
        }
        diagnosticsGeneration = null
        diagnosticsQueue = null
        if (!ownsCurrentGeneration) {
            // A newer service generation exists: this old instance must not restart, clear its running marker or
            // alter recovery decisions. Only its own lease is released after its drain.
            pendingExplicitRecovery = false
            restartAfterStop = false
            writerLease?.release()
            writerLease = null
            activityWatchOnly = false
            visibleRealtimeOnly = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val recoveryRequired = RecorderStorageRecoveryGate.isRequired(prefs)
        val explicitRecoveryDrain = pendingExplicitRecovery
        if ((explicitRecoveryDrain ||
                RecorderStorageRecoveryGate.allowsAutomaticRestartAfterDrain(recoveryRequired, restartAfterStop)) &&
            !ExplicitAppExit.isRequested(this) && !RestoreQuiescenceGate.isExclusive()) {
            restartAfterStop = false
            stopPending = false
            writer = writerQueueFactory?.invoke() ?: BoundedLiveWriteQueue()
            requestedActivityWatchOnly = prefs.getBoolean(KEY_ACTIVITY_WATCH, requestedActivityWatchOnly)
            requestedVisibleRealtimeOnly = prefs.getBoolean(KEY_VISIBLE_REALTIME, requestedVisibleRealtimeOnly)
            startCollection()
            return
        }
        pendingExplicitRecovery = false
        restartAfterStop = false
        writerLease?.release()
        writerLease = null
        activityWatchOnly = false
        visibleRealtimeOnly = false
        prefs.edit().putBoolean(KEY_RUNNING, false).apply()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @Volatile private var lastReadingNotifiedMs = 0L

    @SuppressLint("NotificationPermission") // Runtime permission checked immediately below; foreground service remains active without it.
    private fun updateNotification(message: String) {
        // Foreground-service notification is handled by startForeground; optional updates
        // must respect the Android 13+ notification runtime permission.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(ID, notification(message))
    }

    private fun notification(message: String): Notification {
        val stop = PendingIntent.getService(this, 0,
            Intent(this, CirqaContinuousRecordingService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_USER_STOP, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.svc_title))
            .setContentText(message)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.svc_stop), stop).build())
            .build()
    }

    override fun onDestroy() {
        destroyed = true
        if (running) stopCollection("service_destroyed")
        stopRecorderDiagnosticsSampling()
        diagnosticsGeneration?.let { generation ->
            try {
                RecorderLiveQueueDiagnosticsStore.markServiceDestroyed(
                    this, generation, writer.snapshot(), recorderWritePhases.snapshot(),
                    generationStartedAtElapsedMs = diagnosticsGenerationStartedAtElapsedMs,
                )
            } catch (_: Exception) {
                // Best effort only; a destroyed service must never fail or extend shutdown for diagnostics.
            }
        }
        diagnosticSampler.shutdownNow()
        // Accepted writes drain before the lifecycle-owned helper closes and before any writer lease release.
        writer.shutdown {
            try {
                closeOwnedRecorderStore()
            } catch (_: Throwable) {
                // Close failure was persisted by closeOwnedRecorderStore; onDestroy never releases the lease and never
                // starts a replacement writer/store.
            }
        }
        super.onDestroy()
    }
}

/** The reading counter in the recording notification: the first reading at once, then at most once a minute. */
internal object ReadingNotificationThrottle {
    const val INTERVAL_MS = 60_000L
    fun due(readings: Int, lastNotifiedMs: Long, nowMs: Long): Boolean =
        readings <= 1 || lastNotifiedMs == 0L || nowMs - lastNotifiedMs >= INTERVAL_MS || nowMs < lastNotifiedMs
}

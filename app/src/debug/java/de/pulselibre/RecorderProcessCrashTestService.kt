package de.pulselibre

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteFullException
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Debug-only child process used by API tests to SIGKILL the real recorder at controlled write/fault boundaries.
 * The recorder host service and this orchestrator share one isolated process so killing it also kills in-flight and
 * queued writes without terminating the instrumentation process.
 */
class RecorderProcessCrashTestService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val root = intent?.getStringExtra(EXTRA_ROOT)?.let(::File)
        val phase = intent?.getStringExtra(EXTRA_PHASE)
        val runToken = intent?.getStringExtra(EXTRA_RUN_TOKEN)
        if (root == null || phase !in setOf(PHASE_QUEUE_KILL, PHASE_FAULT_KILL, PHASE_VERIFY_RECOVERY) ||
            runToken == null || !runToken.matches(Regex("[0-9a-f]{32}"))) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val signals = File(root, "process_crash_signals").apply { mkdirs() }
        try {
            check(root.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator)) {
                "Crash-test files must remain under the app cache directory"
            }
            promoteToForeground()
            publishMarker(signals, "started", "$runToken|${Process.myPid()}")
            if (phase != PHASE_VERIFY_RECOVERY) clearRecorderState()
        } catch (failure: Throwable) {
            publishFailure(signals, runToken, failure)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        Thread({
            try {
                when (phase) {
                    PHASE_QUEUE_KILL -> runQueueKill(root, signals, runToken)
                    PHASE_FAULT_KILL -> runFaultKill(signals, runToken)
                    PHASE_VERIFY_RECOVERY -> {
                        runVerifyRecovery(signals, runToken)
                        stopSelf()
                    }
                    else -> error("Unknown crash-test phase: $phase")
                }
            } catch (failure: Throwable) {
                publishFailure(signals, runToken, failure)
                stopSelf()
            }
        }, "recorder-process-crash-test").start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun clearRecorderState() {
        getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE).edit().clear().commit()
        getSharedPreferences(EXPLICIT_APP_EXIT_PREFS, MODE_PRIVATE).edit().clear().commit()
    }

    private fun runQueueKill(root: File, signals: File, runToken: String) {
        val ownedQueue = AtomicReference<BoundedLiveWriteQueue?>()
        CirqaContinuousRecordingService.writerQueueFactory = {
            BoundedLiveWriteQueue(capacity = 8).also { ownedQueue.set(it) }
        }
        CirqaContinuousRecordingService.linkFactory = { EmittingLink(listOf(101, 102, 103, 104, 105)) }
        CirqaContinuousRecordingService.logFactory = { appContext ->
            var readingAppends = 0
            val store = CirqaEventLineStore { line ->
                if (JSONObject(line).optString("type") == "reading") {
                    readingAppends++
                    if (readingAppends == 2) {
                        publishMarker(signals, "writer_blocked", "$runToken|${Process.myPid()}")
                        CountDownLatch(1).await(2, TimeUnit.MINUTES)
                        return@CirqaEventLineStore false
                    }
                }
                CirqaDatabase(appContext).use { db -> db.insertLine(line) }
            }
            CirqaLocalLog(store)
        }
        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderCrashTestHostService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START)
                .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
        )
        val deadline = SystemClock.elapsedRealtime() + 30_000
        var published = false
        while (SystemClock.elapsedRealtime() < deadline) {
            val snapshot = ownedQueue.get()?.snapshot()
            if (snapshot != null && snapshot.inFlight >= 4) {
                publishMarker(signals, "queue_loaded", "$runToken|inFlight=${snapshot.inFlight}|persisted=${snapshot.persisted}")
                published = true
                break
            }
            Thread.sleep(25)
        }
        check(published) { "Recorder queue did not reach four accepted/in-flight writes" }
        check(File(root, "process_crash_signals/writer_blocked").isFile) { "Writer did not block on the second reading" }
        CountDownLatch(1).await(2, TimeUnit.MINUTES)
    }

    private fun runFaultKill(signals: File, runToken: String) {
        val prefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        CirqaContinuousRecordingService.writerQueueFactory = { BoundedLiveWriteQueue(capacity = 8) }
        CirqaContinuousRecordingService.linkFactory = { EmittingLink(listOf(101)) }
        CirqaContinuousRecordingService.logFactory = { appContext ->
            val store = CirqaEventLineStore { line ->
                if (JSONObject(line).optString("type") == "reading") {
                    publishMarker(signals, "fault_injected", "$runToken|${Process.myPid()}")
                    throw SQLiteFullException("synthetic SQLITE_FULL")
                }
                CirqaDatabase(appContext).use { db -> db.insertLine(line) }
            }
            CirqaLocalLog(store)
        }
        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderCrashTestHostService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START)
                .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
        )
        val deadline = SystemClock.elapsedRealtime() + 30_000
        var recorded = false
        while (SystemClock.elapsedRealtime() < deadline) {
            if (RecorderStorageRecoveryGate.isRequired(prefs) && RecorderStorageFaultStore.read(prefs).active) {
                publishMarker(
                    signals,
                    "fault_recorded",
                    "$runToken|cause=${RecorderStorageFaultStore.read(prefs).cause}",
                )
                recorded = true
                break
            }
            Thread.sleep(25)
        }
        check(recorded) { "Recorder fault and recovery gate were not recorded" }
        CountDownLatch(1).await(2, TimeUnit.MINUTES)
    }

    private fun runVerifyRecovery(signals: File, runToken: String) {
        val prefs = getSharedPreferences(CirqaContinuousRecordingService.PREFS, MODE_PRIVATE)
        check(RecorderStorageRecoveryGate.isRequired(prefs)) {
            "Persisted recovery interlock was missing in the fresh verification process"
        }
        val linkCalls = AtomicInteger(0)
        CirqaContinuousRecordingService.writerQueueFactory = { BoundedLiveWriteQueue() }
        CirqaContinuousRecordingService.linkFactory = {
            linkCalls.incrementAndGet()
            EmittingLink(emptyList())
        }
        CirqaContinuousRecordingService.logFactory = { appContext -> CirqaLocalLog(appContext) }

        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderCrashTestHostService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START),
        )
        Thread.sleep(700)
        val automaticCalls = linkCalls.get()
        check(automaticCalls == 0) { "Automatic start crossed persisted recovery interlock: $automaticCalls links" }
        check(RecorderStorageRecoveryGate.isRequired(prefs)) {
            "Automatic start cleared persisted recovery interlock"
        }

        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderCrashTestHostService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START)
                .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
        )
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline &&
            (linkCalls.get() == 0 || RecorderStorageRecoveryGate.isRequired(prefs))) {
            Thread.sleep(25)
        }
        val explicitCalls = linkCalls.get()
        val gateCleared = !RecorderStorageRecoveryGate.isRequired(prefs)
        check(explicitCalls > 0 && gateCleared) {
            "Explicit start did not clear recovery interlock and create a link: calls=$explicitCalls cleared=$gateCleared"
        }

        startService(Intent(this, RecorderCrashTestHostService::class.java)
            .setAction(CirqaContinuousRecordingService.ACTION_STOP))
        val stopDeadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < stopDeadline &&
            prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)) {
            Thread.sleep(25)
        }
        publishMarker(
            signals,
            "verify_done",
            "$runToken|automatic=$automaticCalls|explicit=$explicitCalls|gateCleared=$gateCleared",
        )
    }

    private class EmittingLink(private val bpms: List<Int>) : RecorderLink {
        override var onReading: ((Int, GarminRealtime.Reading) -> Unit)? = null

        override fun startContinuousAllMetrics(result: (String) -> Unit) {
            result("ML-Test: Verbinde")
            if (bpms.isEmpty()) return
            Thread({
                for (bpm in bpms) {
                    onReading?.invoke(6, GarminRealtime.Reading.HeartRate(bpm, null))
                    Thread.sleep(40)
                }
            }, "recorder-crash-readings").start()
        }

        override fun close() { onReading = null }
    }

    private fun promoteToForeground() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(NOTIFICATION_CHANNEL, "Recorder crash test", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, NOTIFICATION_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Recorder crash test")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun publishFailure(signals: File, runToken: String, failure: Throwable) {
        android.util.Log.e("RecorderProcessCrashTest", "Crash-test child failed", failure)
        try {
            publishMarker(
                signals,
                "failure",
                "$runToken|${failure.javaClass.simpleName}:${failure.message?.take(200).orEmpty()}",
            )
        } catch (markerFailure: Throwable) {
            android.util.Log.e("RecorderProcessCrashTest", "Could not publish failure marker", markerFailure)
        }
    }

    private fun publishMarker(directory: File, name: String, contents: String) {
        check(directory.isDirectory || directory.mkdirs()) { "Could not create crash-test signal directory" }
        val target = File(directory, name)
        val temporary = File.createTempFile(".$name-", ".tmp", directory)
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(contents.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            check(temporary.renameTo(target)) { "Atomic marker rename failed for $name" }
        } finally {
            temporary.delete()
        }
    }

    companion object {
        const val EXTRA_ROOT = "recorder_crash_root"
        const val EXTRA_PHASE = "recorder_crash_phase"
        const val EXTRA_RUN_TOKEN = "recorder_crash_run_token"
        const val PHASE_QUEUE_KILL = "queue_kill"
        const val PHASE_FAULT_KILL = "fault_kill"
        const val PHASE_VERIFY_RECOVERY = "verify_recovery"
        private const val EXPLICIT_APP_EXIT_PREFS = "explicit_app_exit"
        private const val NOTIFICATION_CHANNEL = "recorder_process_crash_test"
        private const val NOTIFICATION_ID = 1499
    }
}

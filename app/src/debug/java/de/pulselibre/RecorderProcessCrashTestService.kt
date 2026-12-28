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
import android.util.Log
import android.util.Xml
import androidx.core.content.ContextCompat
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.xmlpull.v1.XmlPullParser

/**
 * Debug-only child process used by API tests to SIGKILL the real recorder at controlled write/fault boundaries.
 * The service is non-exported, accepts only debuggable-emulator runtime calls, and confines every mutation to a
 * canonical per-run cache root plus a per-test prefs/database namespace. The recorder host service and this
 * orchestrator share one isolated process so killing it also kills in-flight and queued writes without
 * terminating the instrumentation process.
 */
class RecorderProcessCrashTestService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val root = intent?.getStringExtra(EXTRA_ROOT)?.let(::File)
        val phase = intent?.getStringExtra(EXTRA_PHASE)
        val runToken = intent?.getStringExtra(EXTRA_RUN_TOKEN)
        val namespace = intent?.getStringExtra(EXTRA_NAMESPACE)
        if (root == null || phase !in setOf(PHASE_QUEUE_KILL, PHASE_FAULT_KILL, PHASE_VERIFY_RECOVERY,
                PHASE_R1_QUEUE_KILL, PHASE_R1_RESTART, PHASE_CLOSE_FAILURE, PHASE_CLOSE_PREFS_FAILURE) ||
            !RecorderCrashTestIsolation.isToken(runToken) || !RecorderCrashTestIsolation.isToken(namespace)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val token = runToken!!
        val namespaceToken = namespace!!
        val requestedPhase = phase!!
        if (!RecorderCrashTestIsolation.isAuthorizedRuntime(this)) {
            Log.w(TAG, "Rejected crash-test start outside a debuggable emulator")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull()
        val canonicalCache = runCatching { cacheDir.canonicalFile }.getOrNull()
        if (canonicalRoot == null || canonicalCache == null ||
            canonicalRoot.parentFile != canonicalCache ||
            canonicalRoot.name != "recorder-crash-$token" ||
            !canonicalRoot.isDirectory) {
            // Invalid roots are rejected before any mkdir, marker, or data mutation.
            Log.w(TAG, "Rejected invalid crash-test root")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val signals = File(canonicalRoot, "process_crash_signals")
        val canonicalSignals = runCatching { signals.canonicalFile }.getOrNull()
        if (canonicalSignals == null || canonicalSignals.parentFile != canonicalRoot ||
            canonicalSignals.name != "process_crash_signals") {
            Log.w(TAG, "Rejected invalid crash-test signal path")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            promoteToForeground()
            check(canonicalSignals.isDirectory || canonicalSignals.mkdirs()) {
                "Could not create crash-test signal directory"
            }
            publishMarker(canonicalSignals, "started", "$token|${Process.myPid()}")
            if (requestedPhase != PHASE_VERIFY_RECOVERY) clearRecorderState(namespaceToken)
        } catch (failure: Throwable) {
            publishFailure(canonicalSignals, token, failure)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        Thread({
            try {
                when (requestedPhase) {
                    PHASE_QUEUE_KILL -> runQueueKill(canonicalSignals, token, namespaceToken)
                    PHASE_FAULT_KILL -> runFaultKill(canonicalSignals, token, namespaceToken)
                    PHASE_VERIFY_RECOVERY -> {
                        runVerifyRecovery(canonicalSignals, token, namespaceToken)
                        stopSelf()
                    }
                    PHASE_R1_QUEUE_KILL -> runR1QueueKill(canonicalSignals, token, namespaceToken)
                    PHASE_R1_RESTART -> runR1Restart(canonicalSignals, token, namespaceToken)
                    PHASE_CLOSE_FAILURE -> runCloseFailure(canonicalSignals, token, namespaceToken)
                    PHASE_CLOSE_PREFS_FAILURE -> runClosePrefsFailure(canonicalSignals, token, namespaceToken)
                    else -> error("Unknown crash-test phase: $requestedPhase")
                }
            } catch (failure: Throwable) {
                publishFailure(canonicalSignals, token, failure)
                stopSelf()
            }
        }, "recorder-process-crash-test").start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun clearRecorderState(namespace: String) {
        getSharedPreferences(
            RecorderCrashTestIsolation.prefsName(namespace, CirqaContinuousRecordingService.PREFS),
            MODE_PRIVATE,
        ).edit().clear().commit()
        getSharedPreferences(
            RecorderCrashTestIsolation.prefsName(namespace, EXPLICIT_APP_EXIT_PREFS),
            MODE_PRIVATE,
        ).edit().clear().commit()
    }

    private fun namespacedPrefs(namespace: String, name: String) =
        getSharedPreferences(RecorderCrashTestIsolation.prefsName(namespace, name), MODE_PRIVATE)

    private fun readPrefsFromDisk(namespace: String, name: String): Map<String, String> {
        val prefsName = RecorderCrashTestIsolation.prefsName(namespace, name)
        val file = File(dataDir, "shared_prefs/$prefsName.xml")
        if (!file.isFile) return emptyMap()
        val values = mutableMapOf<String, String>()
        val parser = Xml.newPullParser()
        FileInputStream(file).use { input ->
            parser.setInput(input, null)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val key = parser.getAttributeValue(null, "name")
                    if (key != null) values[key] = parser.getAttributeValue(null, "value") ?: parser.nextText()
                }
                event = parser.next()
            }
        }
        return values
    }

    private fun runQueueKill(signals: File, runToken: String, namespace: String) {
        val dbName = RecorderCrashTestIsolation.databaseName(namespace)
        val ownedQueue = AtomicReference<BoundedLiveWriteQueue?>()
        val firstReadingPersisted = AtomicBoolean(false)
        CirqaContinuousRecordingService.writerQueueFactory = {
            BoundedLiveWriteQueue(capacity = 8).also { ownedQueue.set(it) }
        }
        CirqaContinuousRecordingService.linkFactory = { EmittingLink(listOf(101, 102, 103, 104, 105)) }
        CirqaContinuousRecordingService.logFactory = { appContext ->
            var readingAppends = 0
            val store = CirqaEventLineStore { line ->
                if (JSONObject(line).optString("type") == "reading") {
                    readingAppends++
                    if (readingAppends == 1) {
                        val persisted = CirqaDatabase(appContext, dbName).use { db -> db.insertLine(line) }
                        if (persisted) firstReadingPersisted.set(true)
                        return@CirqaEventLineStore persisted
                    }
                    if (readingAppends == 2) {
                        publishMarker(signals, "writer_blocked", "$runToken|${Process.myPid()}")
                        CountDownLatch(1).await(2, TimeUnit.MINUTES)
                        return@CirqaEventLineStore false
                    }
                }
                CirqaDatabase(appContext, dbName).use { db -> db.insertLine(line) }
            }
            CirqaLocalLog(store)
        }
        RecorderCrashTestHostService.namespace = namespace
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
            if (firstReadingPersisted.get() && File(signals, "writer_blocked").isFile &&
                snapshot != null && snapshot.inFlight >= 4 && snapshot.accepting) {
                publishMarker(
                    signals,
                    "queue_loaded",
                    "$runToken|inFlight=${snapshot.inFlight}|persisted=${snapshot.persisted}|firstReadingPersisted=true",
                )
                published = true
                break
            }
            Thread.sleep(25)
        }
        check(published) { "Recorder queue did not reach persisted-prefix plus blocked/queued writes" }
        CountDownLatch(1).await(2, TimeUnit.MINUTES)
    }

    private fun runFaultKill(signals: File, runToken: String, namespace: String) {
        val prefs = namespacedPrefs(namespace, CirqaContinuousRecordingService.PREFS)
        val dbName = RecorderCrashTestIsolation.databaseName(namespace)
        CirqaContinuousRecordingService.writerQueueFactory = { BoundedLiveWriteQueue(capacity = 8) }
        CirqaContinuousRecordingService.linkFactory = { EmittingLink(listOf(101)) }
        CirqaContinuousRecordingService.logFactory = { appContext ->
            val store = CirqaEventLineStore { line ->
                if (JSONObject(line).optString("type") == "reading") {
                    publishMarker(signals, "fault_injected", "$runToken|${Process.myPid()}")
                    throw SQLiteFullException("synthetic SQLITE_FULL")
                }
                CirqaDatabase(appContext, dbName).use { db -> db.insertLine(line) }
            }
            CirqaLocalLog(store)
        }
        RecorderCrashTestHostService.namespace = namespace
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

    private fun runR1QueueKill(signals: File, runToken: String, namespace: String) {
        val ownedQueue = AtomicReference<BoundedLiveWriteQueue?>()
        val readingAttempts = AtomicInteger(0)
        val persistedReadings = AtomicInteger(0)
        CirqaContinuousRecordingService.writerQueueFactory = {
            BoundedLiveWriteQueue(capacity = 8).also { ownedQueue.set(it) }
        }
        CirqaContinuousRecordingService.linkFactory = { EmittingLink(listOf(101, 102, 103, 104, 105)) }
        CirqaContinuousRecordingService.logFactory = null
        RecorderCrashTestHostService.namespace = namespace
        CirqaDatabaseEventLineStore.beforeInsertForTest = { line ->
            if (JSONObject(line).optString("type") == "reading" &&
                readingAttempts.incrementAndGet() == 2) {
                publishMarker(signals, "writer_blocked", "$runToken|${Process.myPid()}")
                CountDownLatch(1).await(2, TimeUnit.MINUTES)
            }
        }
        CirqaDatabaseEventLineStore.afterInsertForTest = { line, persisted ->
            if (persisted && JSONObject(line).optString("type") == "reading" &&
                persistedReadings.incrementAndGet() == 1) {
                publishMarker(signals, "first_reading_persisted", "$runToken|${Process.myPid()}")
            }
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
            if (persistedReadings.get() == 1 && File(signals, "writer_blocked").isFile &&
                snapshot != null && snapshot.inFlight >= 4 && snapshot.accepting) {
                publishMarker(
                    signals,
                    "queue_loaded",
                    "$runToken|inFlight=${snapshot.inFlight}|persisted=${snapshot.persisted}|firstReadingPersisted=true",
                )
                published = true
                break
            }
            Thread.sleep(25)
        }
        check(published) { "R1 recorder queue did not reach persisted-prefix plus blocked/queued writes" }
        CountDownLatch(1).await(2, TimeUnit.MINUTES)
    }

    private fun runR1Restart(signals: File, runToken: String, namespace: String) {
        val dbName = RecorderCrashTestIsolation.databaseName(namespace)
        CirqaDatabaseEventLineStore.beforeInsertForTest = null
        CirqaDatabaseEventLineStore.afterInsertForTest = null
        CirqaContinuousRecordingService.writerQueueFactory = { BoundedLiveWriteQueue(capacity = 8) }
        CirqaContinuousRecordingService.linkFactory = { EmittingLink(listOf(106)) }
        CirqaContinuousRecordingService.logFactory = null
        RecorderCrashTestHostService.namespace = namespace
        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderCrashTestHostService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START)
                .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
        )
        val deadline = SystemClock.elapsedRealtime() + 30_000
        var persisted = false
        while (SystemClock.elapsedRealtime() < deadline) {
            val bpm = runCatching {
                CirqaDatabase(this, dbName).use { database ->
                    database.allLines().map(::JSONObject).firstOrNull {
                        it.optString("type") == "reading" && it.optInt("bpm") == 106
                    }?.optInt("bpm")
                }
            }.getOrNull()
            if (bpm == 106) {
                publishMarker(signals, "restart_persisted", "$runToken|bpm=106|${Process.myPid()}")
                persisted = true
                break
            }
            Thread.sleep(25)
        }
        check(persisted) { "Fresh R1 lifecycle after process kill did not persist reading 106" }
        CountDownLatch(1).await(2, TimeUnit.MINUTES)
    }

    private fun runCloseFailure(signals: File, runToken: String, namespace: String) {
        val prefs = namespacedPrefs(namespace, CirqaContinuousRecordingService.PREFS)
        val dbName = RecorderCrashTestIsolation.databaseName(namespace)
        CirqaContinuousRecordingService.writerQueueFactory = { BoundedLiveWriteQueue(capacity = 8) }
        CirqaContinuousRecordingService.linkFactory = { EmittingLink(listOf(101)) }
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.recorderStoreFactoryForTest = {
            CirqaDatabaseEventLineStore {
                object : CirqaLineHandle {
                    override fun insertLine(line: String): Boolean = true
                    override fun close() {
                        publishMarker(signals, "close_attempted", "$runToken|${Process.myPid()}")
                        throw IllegalStateException("synthetic physical close failure")
                    }
                }
            }
        }
        RecorderCrashTestHostService.namespace = namespace
        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderCrashTestHostService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START)
                .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
        )
        val runningDeadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < runningDeadline &&
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)) {
            Thread.sleep(25)
        }
        check(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)) {
            "Close-failure service did not start"
        }
        startService(Intent(this, RecorderCrashTestHostService::class.java)
            .setAction(CirqaContinuousRecordingService.ACTION_STOP)
            .putExtra(CirqaContinuousRecordingService.EXTRA_USER_STOP, true))
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var recorded = false
        while (SystemClock.elapsedRealtime() < deadline) {
            val durablePrefs = readPrefsFromDisk(namespace, CirqaContinuousRecordingService.PREFS)
            if (File(signals, "close_attempted").isFile &&
                durablePrefs[RecorderStorageRecoveryGate.KEY_REQUIRED] == "true" &&
                durablePrefs[RecorderStorageRecoveryGate.KEY_DIAGNOSTIC_CODE] ==
                RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED &&
                durablePrefs[CirqaContinuousRecordingService.KEY_STOP_REQUESTED] == "true") {
                publishMarker(
                    signals,
                    "close_failure_recorded",
                    "$runToken|durable=true|diagnostic=${durablePrefs[RecorderStorageRecoveryGate.KEY_DIAGNOSTIC_CODE]}|" +
                        "running=${durablePrefs[CirqaContinuousRecordingService.KEY_RUNNING]}|db=$dbName",
                )
                recorded = true
                break
            }
            Thread.sleep(25)
        }
        check(recorded) {
            val durablePrefs = readPrefsFromDisk(namespace, CirqaContinuousRecordingService.PREFS)
            "Close failure diagnostic was not durable on disk: " +
                "inProcessGate=${RecorderStorageRecoveryGate.isRequired(prefs)} " +
                "inProcessCode=${RecorderStorageRecoveryGate.diagnosticCode(prefs)} " +
                "diskGate=${durablePrefs[RecorderStorageRecoveryGate.KEY_REQUIRED]} " +
                "diskCode=${durablePrefs[RecorderStorageRecoveryGate.KEY_DIAGNOSTIC_CODE]} " +
                "diskSessionOpen=${durablePrefs[RecorderStorageRecoveryGate.KEY_SESSION_OPEN]} " +
                "stopRequested=${durablePrefs[CirqaContinuousRecordingService.KEY_STOP_REQUESTED]}"
        }
        CountDownLatch(1).await(2, TimeUnit.MINUTES)
    }

    private fun runClosePrefsFailure(signals: File, runToken: String, namespace: String) {
        val prefs = namespacedPrefs(namespace, CirqaContinuousRecordingService.PREFS)
        val dbName = RecorderCrashTestIsolation.databaseName(namespace)
        CirqaContinuousRecordingService.writerQueueFactory = { BoundedLiveWriteQueue(capacity = 8) }
        CirqaContinuousRecordingService.linkFactory = { EmittingLink(listOf(101)) }
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.recorderStoreFactoryForTest = {
            CirqaDatabaseEventLineStore {
                object : CirqaLineHandle {
                    override fun insertLine(line: String): Boolean = true
                    override fun close() {
                        publishMarker(signals, "close_attempted", "$runToken|${Process.myPid()}")
                        throw IllegalStateException("synthetic physical close failure during prefs failure")
                    }
                }
            }
        }
        RecorderCrashTestHostService.namespace = namespace
        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderCrashTestHostService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START)
                .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
        )
        val runningDeadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < runningDeadline &&
            !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)) {
            Thread.sleep(25)
        }
        check(prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false)) {
            "Close-failure-with-prefs-failure service did not start"
        }
        check(prefs.getBoolean(RecorderStorageRecoveryGate.KEY_SESSION_OPEN, false)) {
            "Session safety state was not persisted before recording started"
        }
        // From now on every SharedPreferences commit/apply fails, simulating an unwritable disk at close time.
        RecorderCrashTestHostService.failPrefsCommitForTest = true
        startService(Intent(this, RecorderCrashTestHostService::class.java)
            .setAction(CirqaContinuousRecordingService.ACTION_STOP)
            .putExtra(CirqaContinuousRecordingService.EXTRA_USER_STOP, true))
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var recorded = false
        while (SystemClock.elapsedRealtime() < deadline) {
            if (File(signals, "close_attempted").isFile &&
                RecorderStorageRecoveryGate.isRequired(prefs) &&
                RecorderStorageRecoveryGate.diagnosticCode(prefs) ==
                RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED) {
                publishMarker(
                    signals,
                    "close_prefs_failure_recorded",
                    "$runToken|gate=${RecorderStorageRecoveryGate.isRequired(prefs)}|diagnostic=${
                        RecorderStorageRecoveryGate.diagnosticCode(prefs)
                    }",
                )
                recorded = true
                break
            }
            Thread.sleep(25)
        }
        check(recorded) {
            "Close failure with failed prefs did not stay fail-closed in-process: gate=${
                RecorderStorageRecoveryGate.isRequired(prefs)
            } code=${RecorderStorageRecoveryGate.diagnosticCode(prefs)}"
        }
        CountDownLatch(1).await(2, TimeUnit.MINUTES)
    }

    private fun runVerifyRecovery(signals: File, runToken: String, namespace: String) {
        val prefs = namespacedPrefs(namespace, CirqaContinuousRecordingService.PREFS)
        val dbName = RecorderCrashTestIsolation.databaseName(namespace)
        check(RecorderStorageRecoveryGate.isRequired(prefs)) {
            "Persisted recovery interlock was missing in the fresh verification process"
        }
        val linkCalls = AtomicInteger(0)
        val automaticHandled = CountDownLatch(1)
        val automaticDestroyed = CountDownLatch(1)
        val automaticResult = AtomicReference<Int?>()
        val explicitHandled = CountDownLatch(1)
        RecorderCrashTestHostService.namespace = namespace
        RecorderCrashTestHostService.onDestroyObserved = { automaticDestroyed.countDown() }
        RecorderCrashTestHostService.onStartHandled = { intent, result ->
            if (intent?.action == CirqaContinuousRecordingService.ACTION_START &&
                !intent.getBooleanExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, false)) {
                automaticResult.set(result)
                automaticHandled.countDown()
            }
        }
        CirqaContinuousRecordingService.writerQueueFactory = { BoundedLiveWriteQueue() }
        CirqaContinuousRecordingService.linkFactory = {
            linkCalls.incrementAndGet()
            EmittingLink(emptyList())
        }
        CirqaContinuousRecordingService.logFactory = { appContext ->
            CirqaLocalLog(CirqaEventLineStore { line ->
                CirqaDatabase(appContext, dbName).use { db -> db.insertLine(line) }
            })
        }

        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderCrashTestHostService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START),
        )
        check(automaticHandled.await(10, TimeUnit.SECONDS)) {
            "Automatic start decision was not processed"
        }
        check(automaticDestroyed.await(10, TimeUnit.SECONDS)) {
            "Rejected automatic start did not stop the host service"
        }
        val automaticCalls = linkCalls.get()
        check(automaticCalls == 0) { "Automatic start crossed persisted recovery interlock: $automaticCalls links" }
        check(RecorderStorageRecoveryGate.isRequired(prefs)) {
            "Automatic start cleared persisted recovery interlock"
        }
        check(automaticResult.get() == Service.START_NOT_STICKY) {
            "Rejected automatic start returned an unexpected result: ${automaticResult.get()}"
        }

        val diagnosticBeforeExplicit = RecorderStorageRecoveryGate.diagnosticCode(prefs)
        RecorderCrashTestHostService.onDestroyObserved = null
        RecorderCrashTestHostService.onStartHandled = { intent, result ->
            if (intent?.action == CirqaContinuousRecordingService.ACTION_START &&
                intent.getBooleanExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, false)) {
                explicitHandled.countDown()
            }
        }
        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderCrashTestHostService::class.java)
                .setAction(CirqaContinuousRecordingService.ACTION_START)
                .putExtra(CirqaContinuousRecordingService.EXTRA_EXPLICIT_USER_START, true),
        )
        check(explicitHandled.await(10, TimeUnit.SECONDS)) {
            "Explicit start decision was not processed"
        }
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
            "$runToken|automatic=$automaticCalls|explicit=$explicitCalls|gateCleared=$gateCleared|" +
                "diagnosticBefore=${diagnosticBeforeExplicit ?: "null"}",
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
        Log.e(TAG, "Crash-test child failed", failure)
        try {
            publishMarker(
                signals,
                "failure",
                "$runToken|${failure.javaClass.simpleName}:${failure.message?.take(200).orEmpty()}",
            )
        } catch (markerFailure: Throwable) {
            Log.e(TAG, "Could not publish failure marker", markerFailure)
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
        private const val TAG = "RecorderProcessCrashTest"
        const val EXTRA_ROOT = "recorder_crash_root"
        const val EXTRA_PHASE = "recorder_crash_phase"
        const val EXTRA_RUN_TOKEN = "recorder_crash_run_token"
        const val EXTRA_NAMESPACE = "recorder_crash_namespace"
        const val PHASE_QUEUE_KILL = "queue_kill"
        const val PHASE_FAULT_KILL = "fault_kill"
        const val PHASE_VERIFY_RECOVERY = "verify_recovery"
        const val PHASE_R1_QUEUE_KILL = "r1_queue_kill"
        const val PHASE_R1_RESTART = "r1_restart"
        const val PHASE_CLOSE_FAILURE = "close_failure"
        const val PHASE_CLOSE_PREFS_FAILURE = "close_prefs_failure"
        private const val EXPLICIT_APP_EXIT_PREFS = "explicit_app_exit"
        private const val NOTIFICATION_CHANNEL = "recorder_process_crash_test"
        private const val NOTIFICATION_ID = 1499
    }
}

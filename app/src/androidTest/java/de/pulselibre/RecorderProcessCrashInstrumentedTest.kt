package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.util.Xml
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Emulator-only SIGKILL coverage for the real recorder service in an isolated debug process. All recorder state,
 * events, and recovery markers live in a per-test database/prefs namespace; production app data is never read,
 * cleared, or written. The synthetic link and injected SQLite failure exercise process death with accepted/in-flight
 * writes and the persisted recovery interlock; this is not physical hardware, power-loss, or filesystem-exhaustion
 * evidence.
 */
@RunWith(AndroidJUnit4::class)
class RecorderProcessCrashInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS).forEach {
            try { automation.grantRuntimePermission(context.packageName, it) } catch (_: Exception) { }
        }
    }

    @Test
    fun processKillDuringLiveWriteLeavesOnlyPersistedPrefixWithoutDuplicates() {
        val runToken = newToken()
        val namespace = newToken()
        val root = createRoot(runToken)
        val signals = File(root, "process_crash_signals")
        var childPid = -1
        try {
            childPid = startChild(root, RecorderProcessCrashTestService.PHASE_QUEUE_KILL, runToken, namespace)
            awaitSignal(signals, "queue_loaded", runToken, 60)
            val loaded = File(signals, "queue_loaded").readText().trim()
            assertTrue("queue_loaded must confirm the persisted first reading and blocked/queued writes: $loaded",
                loaded.contains("firstReadingPersisted=true"))
            assertTrue("writer must be blocked on the second reading", File(signals, "writer_blocked").isFile)
            assertTrue("child PID/token ownership must be revalidated immediately before SIGKILL",
                ownsChild(childPid, runToken, signals))
            Process.killProcess(childPid)
            awaitProcessExit(childPid, runToken, signals)
            childPid = -1

            val events = CirqaDatabase(context, RecorderCrashTestIsolation.databaseName(namespace)).use { db ->
                db.allLines().map(::JSONObject)
            }
            val readings = events.filter { it.optString("type") == "reading" }
            assertEquals("only the first persisted reading may survive process death",
                listOf(101), readings.map { it.optInt("bpm") })
            assertTrue("session_start must have been persisted before the blocked write",
                events.any { it.optString("type") == "session_start" })
            assertFalse("accepted queued readings must not appear persisted",
                readings.any { it.optInt("bpm") in 102..105 })
            assertEquals("process death must not duplicate the persisted reading",
                1, readings.count { it.optInt("bpm") == 101 })
        } finally {
            if (childPid > 0) killOwnedChild(childPid, runToken, signals)
            root.deleteRecursively()
            cleanupNamespace(namespace)
        }
    }

    @Test
    fun r1HelperReuseProcessKillPreservesConfirmedPrefixAndRestartUsesFreshLifecycle() {
        val runToken = newToken()
        val namespace = newToken()
        val root = createRoot(runToken)
        val signals = File(root, "process_crash_signals")
        var childPid = -1
        var cleanupToken = runToken
        var cleanupRoot = root
        var cleanupSignals = signals
        try {
            childPid = startChild(root, RecorderProcessCrashTestService.PHASE_R1_QUEUE_KILL, runToken, namespace)
            awaitSignal(signals, "queue_loaded", runToken, 60)
            val loaded = File(signals, "queue_loaded").readText().trim()
            assertTrue("R1 queue_loaded must confirm the persisted prefix and blocked/queued writes: $loaded",
                loaded.contains("firstReadingPersisted=true"))
            assertTrue("writer must be blocked on the second reading", File(signals, "writer_blocked").isFile)
            assertTrue("child PID/token ownership must be revalidated immediately before SIGKILL",
                ownsChild(childPid, runToken, signals))
            Process.killProcess(childPid)
            awaitProcessExit(childPid, runToken, signals)
            childPid = -1

            val events = CirqaDatabase(context, RecorderCrashTestIsolation.databaseName(namespace)).use { db ->
                db.allLines().map(::JSONObject)
            }
            val readings = events.filter { it.optString("type") == "reading" }
            assertEquals("only the first confirmed reading may survive process death with the reused helper",
                listOf(101), readings.map { it.optInt("bpm") })
            assertTrue("session_start must have been persisted before the blocked write",
                events.any { it.optString("type") == "session_start" })
            assertFalse("accepted queued readings must not appear persisted",
                readings.any { it.optInt("bpm") in 102..105 })
            assertEquals("process death must not duplicate the confirmed reading",
                1, readings.count { it.optInt("bpm") == 101 })

            val restartToken = newToken()
            val restartRoot = createRoot(restartToken)
            val restartSignals = File(restartRoot, "process_crash_signals")
            cleanupToken = restartToken
            cleanupRoot = restartRoot
            cleanupSignals = restartSignals
            childPid = startChild(restartRoot, RecorderProcessCrashTestService.PHASE_R1_RESTART, restartToken, namespace)
            awaitSignal(restartSignals, "restart_persisted", restartToken, 60)
            assertTrue("fresh lifecycle child ownership must be revalidated before SIGKILL",
                ownsChild(childPid, restartToken, restartSignals))
            Process.killProcess(childPid)
            awaitProcessExit(childPid, restartToken, restartSignals)
            childPid = -1

            val after = CirqaDatabase(context, RecorderCrashTestIsolation.databaseName(namespace)).use { db ->
                db.allLines().map(::JSONObject)
            }
            val readingsAfter = after.filter { it.optString("type") == "reading" }
            assertEquals("fresh helper after process death persists the new reading without duplicating the prefix",
                listOf(101, 106), readingsAfter.map { it.optInt("bpm") })
        } finally {
            if (childPid > 0) killOwnedChild(childPid, cleanupToken, cleanupSignals)
            cleanupRoot.deleteRecursively()
            if (cleanupRoot !== root) root.deleteRecursively()
            cleanupNamespace(namespace)
        }
    }

    @Test
    fun recoveryInterlockSurvivesProcessKillAndBlocksAutomaticRestart() {
        val namespace = newToken()
        val faultToken = newToken()
        val verifyToken = newToken()
        val faultRoot = createRoot(faultToken)
        val verifyRoot = createRoot(verifyToken)
        val faultSignals = File(faultRoot, "process_crash_signals")
        val verifySignals = File(verifyRoot, "process_crash_signals")
        var childPid = -1
        var childToken = faultToken
        var childSignals = faultSignals
        try {
            childPid = startChild(faultRoot, RecorderProcessCrashTestService.PHASE_FAULT_KILL, faultToken, namespace)
            awaitSignal(faultSignals, "fault_recorded", faultToken, 60)
            assertTrue("child PID/token ownership must be revalidated immediately before SIGKILL",
                ownsChild(childPid, faultToken, faultSignals))
            Process.killProcess(childPid)
            awaitProcessExit(childPid, faultToken, faultSignals)
            childPid = -1

            val persisted = readPrefsFromDisk(namespace)
            val durableRecoveryRequired = persisted[RecorderStorageRecoveryGate.KEY_REQUIRED] == "true"
            val durableUnclosedSession = persisted[RecorderStorageRecoveryGate.KEY_SESSION_OPEN] == "true" &&
                !persisted[RecorderStorageRecoveryGate.KEY_SESSION_PROCESS].isNullOrBlank()
            assertTrue(
                "recovery interlock must be durable through either its explicit gate or the pre-persisted " +
                    "unclosed-session marker",
                durableRecoveryRequired || durableUnclosedSession,
            )
            val lastReading = persisted[CirqaContinuousRecordingService.KEY_LAST_READING_MS]
            assertTrue("failed reading must not advance persisted freshness",
                lastReading == null || lastReading.toLongOrNull() == 0L)
            val events = CirqaDatabase(context, RecorderCrashTestIsolation.databaseName(namespace)).use { db ->
                db.allLines().map(::JSONObject)
            }
            assertTrue("failed SQLITE_FULL reading must not be persisted",
                events.none { it.optString("type") == "reading" })

            childPid = startChild(verifyRoot, RecorderProcessCrashTestService.PHASE_VERIFY_RECOVERY,
                verifyToken, namespace)
            childToken = verifyToken
            childSignals = verifySignals
            awaitSignal(verifySignals, "verify_done", verifyToken, 60)
            val marker = File(verifySignals, "verify_done").readText().trim()
            assertTrue(
                "automatic start must be blocked across process death and explicit start must recover: $marker",
                marker.contains("automatic=0|explicit=1|gateCleared=true"),
            )
            killOwnedChild(childPid, verifyToken, verifySignals)
            childPid = -1
            val after = readPrefsFromDisk(namespace)
            assertNotEquals("explicit start clears the durable recovery interlock",
                "true", after[RecorderStorageRecoveryGate.KEY_REQUIRED])
        } finally {
            if (childPid > 0) killOwnedChild(childPid, childToken, childSignals)
            faultRoot.deleteRecursively()
            verifyRoot.deleteRecursively()
            cleanupNamespace(namespace)
        }
    }

    @Test
    fun closeFailurePersistsRecoveryDiagnosticAndBlocksAutomaticStartAcrossProcessRestart() {
        val namespace = newToken()
        val failureToken = newToken()
        val verifyToken = newToken()
        val failureRoot = createRoot(failureToken)
        val verifyRoot = createRoot(verifyToken)
        val failureSignals = File(failureRoot, "process_crash_signals")
        val verifySignals = File(verifyRoot, "process_crash_signals")
        var childPid = -1
        var childToken = failureToken
        var childSignals = failureSignals
        try {
            childPid = startChild(
                failureRoot, RecorderProcessCrashTestService.PHASE_CLOSE_FAILURE, failureToken, namespace,
            )
            awaitSignal(failureSignals, "close_failure_recorded", failureToken, 60)
            assertTrue("close attempt marker is required",
                File(failureSignals, "close_attempted").readText().startsWith("$failureToken|"))
            assertTrue("child PID/token ownership must be revalidated before SIGKILL",
                ownsChild(childPid, failureToken, failureSignals))
            Process.killProcess(childPid)
            awaitProcessExit(childPid, failureToken, failureSignals)
            childPid = -1

            val persisted = readPrefsFromDisk(namespace)
            assertEquals("persistent recovery gate must survive process death",
                "true", persisted[RecorderStorageRecoveryGate.KEY_REQUIRED])
            assertEquals("stable close-failure diagnostic code must survive process death",
                RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED,
                persisted[RecorderStorageRecoveryGate.KEY_DIAGNOSTIC_CODE])
            assertTrue("close failure must persist stop/fail-closed state",
                persisted[CirqaContinuousRecordingService.KEY_STOP_REQUESTED] == "true")

            childPid = startChild(
                verifyRoot, RecorderProcessCrashTestService.PHASE_VERIFY_RECOVERY, verifyToken, namespace,
            )
            childToken = verifyToken
            childSignals = verifySignals
            awaitSignal(verifySignals, "verify_done", verifyToken, 60)
            val marker = File(verifySignals, "verify_done").readText().trim()
            assertTrue(
                "fresh process must block automatic start and allow explicit recovery: $marker",
                marker.contains("automatic=0|explicit=1|gateCleared=true"),
            )
            val after = readPrefsFromDisk(namespace)
            assertNotEquals("explicit start clears durable recovery gate",
                "true", after[RecorderStorageRecoveryGate.KEY_REQUIRED])
            assertFalse("explicit start clears close diagnostic code",
                after.containsKey(RecorderStorageRecoveryGate.KEY_DIAGNOSTIC_CODE))
            killOwnedChild(childPid, verifyToken, verifySignals)
            childPid = -1
        } finally {
            if (childPid > 0) killOwnedChild(childPid, childToken, childSignals)
            failureRoot.deleteRecursively()
            verifyRoot.deleteRecursively()
            cleanupNamespace(namespace)
        }
    }


    @Test
    fun closeFailureWithFailedPrefsCommitSurvivesProcessRestartViaPrePersistedSessionState() {
        val namespace = newToken()
        val failureToken = newToken()
        val verifyToken = newToken()
        val failureRoot = createRoot(failureToken)
        val verifyRoot = createRoot(verifyToken)
        val failureSignals = File(failureRoot, "process_crash_signals")
        val verifySignals = File(verifyRoot, "process_crash_signals")
        var childPid = -1
        var childToken = failureToken
        var childSignals = failureSignals
        try {
            childPid = startChild(
                failureRoot, RecorderProcessCrashTestService.PHASE_CLOSE_PREFS_FAILURE, failureToken, namespace,
            )
            awaitSignal(failureSignals, "close_prefs_failure_recorded", failureToken, 60)
            assertTrue("child PID/token ownership must be revalidated before SIGKILL",
                ownsChild(childPid, failureToken, failureSignals))
            Process.killProcess(childPid)
            awaitProcessExit(childPid, failureToken, failureSignals)
            childPid = -1

            val persisted = readPrefsFromDisk(namespace)
            assertEquals("pre-persisted session safety marker must survive process death",
                "true", persisted[RecorderStorageRecoveryGate.KEY_SESSION_OPEN])
            assertTrue("owning process token is persisted for the session safety marker",
                !persisted[RecorderStorageRecoveryGate.KEY_SESSION_PROCESS].isNullOrBlank())
            assertNotEquals("failed close persistence must not invent a durable gate",
                "true", persisted[RecorderStorageRecoveryGate.KEY_REQUIRED])
            assertFalse("failed close persistence must not invent a durable diagnostic code",
                persisted.containsKey(RecorderStorageRecoveryGate.KEY_DIAGNOSTIC_CODE))

            childPid = startChild(
                verifyRoot, RecorderProcessCrashTestService.PHASE_VERIFY_RECOVERY, verifyToken, namespace,
            )
            childToken = verifyToken
            childSignals = verifySignals
            awaitSignal(verifySignals, "verify_done", verifyToken, 60)
            val marker = File(verifySignals, "verify_done").readText().trim()
            assertTrue("fresh process must block automatic start from pre-persisted session state and recover explicitly: $marker",
                marker.contains("automatic=0|explicit=1|gateCleared=true"))
            assertTrue("fresh process exposes an honest diagnostic before explicit recovery: $marker",
                marker.contains("diagnosticBefore=${RecorderStorageRecoveryGate.DIAGNOSTIC_SESSION_UNCLOSED}"))
            killOwnedChild(childPid, verifyToken, verifySignals)
            childPid = -1
            val after = readPrefsFromDisk(namespace)
            assertNotEquals("explicit recovery clears the durable session safety marker",
                "true", after[RecorderStorageRecoveryGate.KEY_SESSION_OPEN])
            assertNotEquals("explicit recovery clears the durable recovery gate",
                "true", after[RecorderStorageRecoveryGate.KEY_REQUIRED])
            assertFalse("explicit recovery clears close diagnostic",
                after.containsKey(RecorderStorageRecoveryGate.KEY_DIAGNOSTIC_CODE))
        } finally {
            if (childPid > 0) killOwnedChild(childPid, childToken, childSignals)
            failureRoot.deleteRecursively()
            verifyRoot.deleteRecursively()
            cleanupNamespace(namespace)
        }
    }

    private fun newToken(): String = UUID.randomUUID().toString().replace("-", "")

    private fun createRoot(runToken: String): File {
        val root = File(context.cacheDir, "recorder-crash-$runToken")
        assertTrue("per-run crash-test root must be created under the app cache", root.mkdirs())
        return root
    }

    private fun startChild(root: File, phase: String, runToken: String, namespace: String): Int {
        val intent = Intent(context, RecorderProcessCrashTestService::class.java)
            .setAction(ACTION_START_CRASH_CHILD)
            .putExtra(RecorderProcessCrashTestService.EXTRA_ROOT, root.canonicalPath)
            .putExtra(RecorderProcessCrashTestService.EXTRA_PHASE, phase)
            .putExtra(RecorderProcessCrashTestService.EXTRA_RUN_TOKEN, runToken)
            .putExtra(RecorderProcessCrashTestService.EXTRA_NAMESPACE, namespace)
        ContextCompat.startForegroundService(context, intent)
        return awaitStarted(File(root, "process_crash_signals"), runToken, 30)
    }

    private fun awaitStarted(signals: File, runToken: String, timeoutSeconds: Long): Int {
        val started = File(signals, "started")
        val failure = File(signals, "failure")
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(timeoutSeconds)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) error("Crash-test child failed before start: ${failure.readText()}")
            if (started.isFile) {
                val parts = started.readText().trim().split('|')
                check(parts.size == 2 && parts[0] == runToken) { "Started marker did not match this test run" }
                val pid = parts[1].toIntOrNull() ?: error("Atomic PID marker contains an invalid PID")
                check(pid > 0 && pid != Process.myPid() && ownsChild(pid, runToken, signals)) {
                    "Started marker does not identify this test's isolated child process"
                }
                return pid
            }
            SystemClock.sleep(25)
        }
        error("Crash-test child did not publish its atomic PID marker within ${timeoutSeconds}s")
    }

    private fun awaitSignal(signals: File, name: String, runToken: String, timeoutSeconds: Long) {
        val signal = File(signals, name)
        val failure = File(signals, "failure")
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(timeoutSeconds)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) error("Crash-test child failed before $name: ${failure.readText()}")
            if (signal.isFile) {
                check(signal.readText().startsWith("$runToken|")) { "Checkpoint marker belongs to another test run" }
                return
            }
            SystemClock.sleep(25)
        }
        error("Crash-test child did not reach $name within ${timeoutSeconds}s")
    }

    private fun ownsChild(pid: Int, runToken: String, signals: File): Boolean {
        if (pid <= 0 || !processHandleIsAlive(pid)) return false
        val marker = runCatching { File(signals, "started").readText().trim() }.getOrNull() ?: return false
        if (marker != "$runToken|$pid") return false
        val cmdline = runCatching {
            File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8).trimEnd('\u0000')
        }.getOrNull() ?: return false
        return cmdline.startsWith("${context.packageName}:recorderCrashTest")
    }

    private fun awaitProcessExit(pid: Int, runToken: String, signals: File) {
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(10)
        while (SystemClock.elapsedRealtime() < deadline && ownsChild(pid, runToken, signals)) SystemClock.sleep(25)
        assertFalse("Owned crash-test child must exit after SIGKILL", ownsChild(pid, runToken, signals))
    }

    private fun killOwnedChild(pid: Int, runToken: String, signals: File) {
        if (!ownsChild(pid, runToken, signals)) return
        Process.killProcess(pid)
        awaitProcessExit(pid, runToken, signals)
    }

    private fun processHandleIsAlive(pid: Int): Boolean = try {
        File("/proc/$pid/stat").let { it.exists() && it.readText().split(' ').getOrNull(2) != "Z" }
    } catch (_: java.io.IOException) { false }

    private fun readPrefsFromDisk(namespace: String): Map<String, String> {
        val prefsName = RecorderCrashTestIsolation.prefsName(namespace, CirqaContinuousRecordingService.PREFS)
        val file = File(context.dataDir, "shared_prefs/$prefsName.xml")
        assertTrue("namespaced recorder prefs file must exist on disk", file.isFile)
        val result = mutableMapOf<String, String>()
        val parser = Xml.newPullParser()
        FileInputStream(file).use { input ->
            parser.setInput(input, null)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val name = parser.getAttributeValue(null, "name")
                    if (name != null) {
                        result[name] = parser.getAttributeValue(null, "value")
                            ?: parser.nextText()
                    }
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun cleanupNamespace(namespace: String) {
        val dbFile = context.getDatabasePath(RecorderCrashTestIsolation.databaseName(namespace))
        listOf(dbFile, File(dbFile.path + "-wal"), File(dbFile.path + "-shm"), File(dbFile.path + "-journal"))
            .forEach { it.delete() }
        listOf(
            RecorderCrashTestIsolation.prefsName(namespace, CirqaContinuousRecordingService.PREFS),
            RecorderCrashTestIsolation.prefsName(namespace, EXPLICIT_APP_EXIT_PREFS),
        ).forEach { File(context.dataDir, "shared_prefs/$it.xml").delete() }
    }

    companion object {
        private const val ACTION_START_CRASH_CHILD = "de.pulselibre.action.RECORDER_CRASH_TEST"
        private const val EXPLICIT_APP_EXIT_PREFS = "explicit_app_exit"
    }
}

package de.pulselibre

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Xml
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Emulator-only SIGKILL coverage for the real recorder service in an isolated debug process. The synthetic link
 * and injected SQLite failure exercise process death with accepted/in-flight writes and the persisted recovery
 * interlock; this is not physical hardware, power-loss, or filesystem-exhaustion evidence.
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
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        context.startService(Intent(context, CirqaContinuousRecordingService::class.java)
            .setAction(CirqaContinuousRecordingService.ACTION_STOP))
        assertTrue(
            "parent process recorder must be stopped and its writer lease released before the crash child starts",
            await(5_000) {
                !prefs.getBoolean(CirqaContinuousRecordingService.KEY_RUNNING, false) &&
                    RestoreQuiescenceGate.awaitWritersIdle(100)
            },
        )
        prefs.edit().clear().commit()
        context.getSharedPreferences("explicit_app_exit", Context.MODE_PRIVATE).edit().clear().commit()
        CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }
        CirqaContinuousRecordingService.linkFactory = null
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.storageFaultPostedForTest = null
    }

    @After
    fun tearDown() {
        val prefs = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        context.getSharedPreferences("explicit_app_exit", Context.MODE_PRIVATE).edit().clear().commit()
        CirqaDatabase(context).use { it.writableDatabase.execSQL("DELETE FROM events") }
        CirqaContinuousRecordingService.linkFactory = null
        CirqaContinuousRecordingService.writerQueueFactory = null
        CirqaContinuousRecordingService.logFactory = null
        CirqaContinuousRecordingService.storageFaultPostedForTest = null
    }

    @Test
    fun processKillDuringLiveWriteLeavesOnlyPersistedPrefixWithoutDuplicates() {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "recorder-crash-").toFile()
        val signals = File(root, "process_crash_signals")
        val runToken = UUID.randomUUID().toString().replace("-", "")
        var childPid = -1
        try {
            childPid = startChild(root, RecorderProcessCrashTestService.PHASE_QUEUE_KILL, runToken)
            awaitSignal(signals, "queue_loaded", runToken, 60)
            assertTrue("writer must be blocked on the second reading",
                File(signals, "writer_blocked").isFile)
            Process.killProcess(childPid)
            awaitProcessExit(childPid, runToken, signals)
            childPid = -1

            val events = CirqaDatabase(context).use { db -> db.allLines().map(::JSONObject) }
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
        }
    }

    @Test
    fun recoveryInterlockSurvivesProcessKillAndBlocksAutomaticRestart() {
        val faultRoot = Files.createTempDirectory(context.cacheDir.toPath(), "recorder-fault-crash-").toFile()
        val verifyRoot = Files.createTempDirectory(context.cacheDir.toPath(), "recorder-verify-crash-").toFile()
        val faultSignals = File(faultRoot, "process_crash_signals")
        val verifySignals = File(verifyRoot, "process_crash_signals")
        val faultToken = UUID.randomUUID().toString().replace("-", "")
        val verifyToken = UUID.randomUUID().toString().replace("-", "")
        var childPid = -1
        try {
            childPid = startChild(faultRoot, RecorderProcessCrashTestService.PHASE_FAULT_KILL, faultToken)
            awaitSignal(faultSignals, "fault_recorded", faultToken, 60)
            Process.killProcess(childPid)
            awaitProcessExit(childPid, faultToken, faultSignals)
            childPid = -1

            val persisted = readPrefsFromDisk()
            assertEquals("recovery interlock must be durably persisted before process death",
                "true", persisted[RecorderStorageRecoveryGate.KEY_REQUIRED])
            val lastReading = persisted[CirqaContinuousRecordingService.KEY_LAST_READING_MS]
            assertTrue("failed reading must not advance persisted freshness",
                lastReading == null || lastReading.toLongOrNull() == 0L)
            val events = CirqaDatabase(context).use { db -> db.allLines().map(::JSONObject) }
            assertTrue("failed SQLITE_FULL reading must not be persisted",
                events.none { it.optString("type") == "reading" })

            childPid = startChild(verifyRoot, RecorderProcessCrashTestService.PHASE_VERIFY_RECOVERY, verifyToken)
            awaitSignal(verifySignals, "verify_done", verifyToken, 60)
            val marker = File(verifySignals, "verify_done").readText().trim()
            assertTrue(
                "automatic start must be blocked across process death and explicit start must recover: $marker",
                marker.contains("automatic=0|explicit=1|gateCleared=true"),
            )
            killOwnedChild(childPid, verifyToken, verifySignals)
            childPid = -1
            val after = readPrefsFromDisk()
            assertNotEquals("explicit start clears the durable recovery interlock",
                "true", after[RecorderStorageRecoveryGate.KEY_REQUIRED])
        } finally {
            if (childPid > 0) killOwnedChild(childPid, verifyToken, verifySignals)
            faultRoot.deleteRecursively()
            verifyRoot.deleteRecursively()
        }
    }

    private fun startChild(root: File, phase: String, runToken: String): Int {
        val command = "am start-foreground-service -n de.pulselibre/.RecorderProcessCrashTestService " +
            "--es ${RecorderProcessCrashTestService.EXTRA_ROOT} ${shellArgument(root.canonicalPath)} " +
            "--es ${RecorderProcessCrashTestService.EXTRA_PHASE} ${shellArgument(phase)} " +
            "--es ${RecorderProcessCrashTestService.EXTRA_RUN_TOKEN} $runToken"
        val start = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        val output = ParcelFileDescriptor.AutoCloseInputStream(start).bufferedReader().use { it.readText() }
        assertTrue(
            "Emulator shell could not start $phase child: $output",
            "Starting service" in output || "Starting foreground service" in output,
        )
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

    private fun await(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return true
            SystemClock.sleep(25)
        }
        return predicate()
    }

    private fun readPrefsFromDisk(): Map<String, String> {
        val file = File(context.dataDir, "shared_prefs/${CirqaContinuousRecordingService.PREFS}.xml")
        assertTrue("recorder prefs file must exist on disk", file.isFile)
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

    private fun shellArgument(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_./-]+"))) { "Unsafe emulator test argument" }
        return value
    }
}

package de.pulselibre

import android.content.Context
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.ParcelFileDescriptor
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import android.os.SystemClock

/** Uses Android SQLite and SIGKILLs a separate app process in the DB-commit/queue-completion window. */
@RunWith(AndroidJUnit4::class)
class FitImportProcessCrashMatrixTest {
    private fun syntheticMonitoringFit(): ByteArray {
        val data = byteArrayOf(
            0x40, 0, 0, 55, 0, 2,
            253.toByte(), 4, 0x86.toByte(),
            27, 1, 0x02,
            0,
            0, 0, 0, 0x50, 72
        )
        val file = ByteArray(14 + data.size + 2)
        file[0] = 14
        file[1] = 0x20
        file[2] = 0x64
        file[4] = data.size.toByte()
        file[5] = (data.size ushr 8).toByte()
        ".FIT".toByteArray().copyInto(file, 8)
        val headerCrc = FitFileHeader.crc16(file, 0, 12)
        file[12] = headerCrc.toByte()
        file[13] = (headerCrc ushr 8).toByte()
        data.copyInto(file, 14)
        val crc = FitFileHeader.crc16(file, 0, file.size - 2)
        file[file.size - 2] = crc.toByte()
        file[file.size - 1] = (crc ushr 8).toByte()
        return file
    }

    @Test fun sqliteCommitSurvivesProcessDeathBeforeQueueCompletion() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "fit-process-crash-").toFile()
        val originals = File(root, "verified_fit")
        val journal = File(root, "fit_import_queue")
        val queue = FitImportQueue(originals, journal)
        val bytes = syntheticMonitoringFit()
        val saved = queue.saveAndEnqueue(bytes)
        val signals = File(root, "process_crash_signals")
        var childPid = -1
        val runToken = UUID.randomUUID().toString().replace("-", "")

        try {
            val start = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                "am startservice -n de.pulselibre/.FitImportCrashTestService " +
                    "--es ${FitImportCrashTestService.EXTRA_ROOT} ${shellArgument(root.canonicalPath)} " +
                    "--es ${FitImportCrashTestService.EXTRA_SHA} ${shellArgument(saved.sha256)} " +
                    "--es ${FitImportCrashTestService.EXTRA_RUN_TOKEN} $runToken"
            )
            val startOutput = ParcelFileDescriptor.AutoCloseInputStream(start).bufferedReader().use { it.readText() }
            assertTrue("Emulator shell could not start crash-test service: $startOutput", "Starting service" in startOutput)
            childPid = awaitStarted(signals, runToken, 30)
            awaitSignal(File(signals, "sqlite_committed"), File(signals, "failure"), runToken, 60)
            assertTrue("Test must kill a distinct OS process", childPid > 0 && childPid != Process.myPid())

            // The import transaction has returned, but FitImportQueue.process has not written COMPLETED.
            assertTrue(File(journal, "${saved.sha256}.job").readText().startsWith("v2|RUNNING|1|"))
            Process.killProcess(childPid)
            awaitProcessExit(childPid, runToken, signals)
            childPid = -1

            val executor = Executors.newSingleThreadExecutor()
            val recovered = try {
                val activeSources = CirqaDatabase(contextForDatabase(context, File(root, "database"))).use { database ->
                    val db = database.readableDatabase
                    val activeGenerationCount = db.rawQuery(
                        "SELECT COUNT(*) FROM fit_active_generations WHERE source_sha256 = ?",
                        arrayOf(saved.sha256)
                    ).use { assertTrue(it.moveToFirst()); it.getInt(0) }
                    assertEquals(1, activeGenerationCount)
                    val activeObservationCount = db.rawQuery(
                        "SELECT COUNT(*) FROM fit_generation_observations o " +
                            "JOIN fit_active_generations a ON a.generation_id = o.generation_id " +
                            "WHERE a.source_sha256 = ?",
                        arrayOf(saved.sha256)
                    ).use { assertTrue(it.moveToFirst()); it.getInt(0) }
                    assertEquals(1, activeObservationCount)
                    db.rawQuery("SELECT source_sha256 FROM fit_active_generations", null).use { cursor ->
                        buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
                    }
                }
                // Acquiring the cross-process worker lock proves the killed process released it.
                val jobs = executor.submit<List<FitImportQueue.Job>> { queue.reconcile(activeSources) }
                    .get(10, TimeUnit.SECONDS)
                activeSources to jobs
            } finally {
                executor.shutdownNow()
            }

            assertEquals(setOf(saved.sha256), recovered.first)
            assertEquals(FitImportQueue.State.COMPLETE, recovered.second.single().state)
            assertArrayEquals(bytes, saved.file.readBytes())
            assertEquals(FitImportQueue.State.COMPLETE,
                queue.process(saved.sha256) { error("Committed source must not be imported twice") }.state)
            CirqaDatabase(contextForDatabase(context, File(root, "database"))).use { database ->
                val count = database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM fit_generation_observations o " +
                        "JOIN fit_active_generations a ON a.generation_id = o.generation_id " +
                        "WHERE a.source_sha256 = ?",
                    arrayOf(saved.sha256)
                ).use { assertTrue(it.moveToFirst()); it.getInt(0) }
                assertEquals(1, count)
            }
        } finally {
            if (childPid > 0) killOwnedChild(childPid, runToken, signals)
            root.deleteRecursively()
        }
    }

    @Test fun processDeathAtOriginalQueueClaimAndCompletionBoundariesRecoversWithoutLosingOriginal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val phases = listOf(
            FitImportCrashTestService.PHASE_ORIGINAL_PUBLISHED,
            FitImportCrashTestService.PHASE_QUEUE_ENQUEUED,
            FitImportCrashTestService.PHASE_QUEUE_RUNNING,
            FitImportCrashTestService.PHASE_QUEUE_COMPLETED
        )
        phases.forEach { phase ->
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "fit-crash-$phase-").toFile()
            val originals = File(root, "verified_fit")
            val journal = File(root, "fit_import_queue")
            val queue = FitImportQueue(originals, journal)
            val bytes = syntheticMonitoringFit()
            val input = File(root, "source.fit").apply { writeBytes(bytes) }
            val expectedSha = CirqaVerifiedFitStore(originals).saveVerified(bytes).sha256

            try {
                when (phase) {
                    FitImportCrashTestService.PHASE_ORIGINAL_PUBLISHED -> {
                        File(originals, "$expectedSha.fit").delete()
                        assertProcessKilledAt(root, phase, null, input)
                        val recovered = queue.reconcile(emptySet()).single()
                        assertEquals(expectedSha, recovered.sha256)
                        assertEquals(FitImportQueue.State.PENDING, recovered.state)
                    }
                    FitImportCrashTestService.PHASE_QUEUE_ENQUEUED -> {
                        File(originals, "$expectedSha.fit").delete()
                        assertProcessKilledAt(root, phase, null, input)
                        val recovered = queue.reconcile(emptySet()).single()
                        assertEquals(FitImportQueue.State.PENDING, recovered.state)
                    }
                    FitImportCrashTestService.PHASE_QUEUE_RUNNING -> {
                        val saved = queue.saveAndEnqueue(bytes)
                        assertProcessKilledAt(root, phase, saved.sha256, null)
                        assertTrue(File(journal, "${saved.sha256}.job").readText().startsWith("v2|RUNNING|1|"))
                        val recovered = queue.reconcile(emptySet()).single()
                        assertEquals(FitImportQueue.State.PENDING, recovered.state)
                        assertEquals(FitImportQueue.State.COMPLETE, queue.process(saved.sha256) { 0 }.state)
                    }
                    FitImportCrashTestService.PHASE_QUEUE_COMPLETED -> {
                        val saved = queue.saveAndEnqueue(bytes)
                        assertProcessKilledAt(root, phase, saved.sha256, null)
                        assertTrue(File(journal, "${saved.sha256}.job").readText().startsWith("v2|COMPLETE|1|"))
                        assertEquals(FitImportQueue.State.COMPLETE, queue.process(saved.sha256) {
                            error("A completed queue record must not be processed twice")
                        }.state)
                    }
                }
                val published = File(originals, "$expectedSha.fit")
                assertArrayEquals("Original bytes after $phase", bytes, published.readBytes())
                assertEquals(expectedSha, queue.reconcile(emptySet()).single().sha256)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test fun sigkillMatrixCoversFsyncRenameAndDirectorySyncBoundaries() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val checkpoints = listOf(
            "original.temp_synced", "original.renamed", "original.directory_synced",
            "journal.pending.temp_synced", "journal.pending.renamed", "journal.pending.directory_synced",
            "journal.running.temp_synced", "journal.running.renamed", "journal.running.directory_synced",
            "journal.complete.temp_synced", "journal.complete.renamed", "journal.complete.directory_synced"
        )
        checkpoints.forEach { checkpoint ->
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "fit-sync-crash-").toFile()
            val originals = File(root, "verified_fit")
            val journal = File(root, "fit_import_queue")
            val queue = FitImportQueue(originals, journal)
            val bytes = syntheticMonitoringFit()
            val input = File(root, "source.fit").apply { writeBytes(bytes) }
            val phase = when {
                checkpoint.startsWith("original.") -> FitImportCrashTestService.PHASE_ORIGINAL_PUBLISHED
                checkpoint.startsWith("journal.pending.") -> FitImportCrashTestService.PHASE_QUEUE_ENQUEUED
                checkpoint.startsWith("journal.running.") -> FitImportCrashTestService.PHASE_QUEUE_RUNNING
                else -> FitImportCrashTestService.PHASE_QUEUE_COMPLETED
            }
            val sha = if (checkpoint.startsWith("original.")) {
                CirqaVerifiedFitStore(originals).saveVerified(bytes).also { File(originals, "${it.sha256}.fit").delete() }.sha256
            } else if (checkpoint.startsWith("journal.pending.")) {
                CirqaVerifiedFitStore(originals).saveVerified(bytes).sha256
            } else {
                queue.saveAndEnqueue(bytes).sha256
            }
            try {
                assertProcessKilledAt(root, phase, sha, input, checkpoint)
                val recovered = queue.reconcile(emptySet()).single()
                assertEquals("Recovered source at $checkpoint", sha, recovered.sha256)
                assertEquals("Uncommitted/inactive DB source must remain importable at $checkpoint",
                    FitImportQueue.State.PENDING, recovered.state)
                assertArrayEquals("Original bytes at $checkpoint", bytes, File(originals, "$sha.fit").readBytes())
                val expectedAttempts = if (checkpoint.startsWith("journal.running.") ||
                    checkpoint.startsWith("journal.complete.")) {
                    if (checkpoint == "journal.running.temp_synced") 0 else 1
                } else 0
                assertEquals("Attempt count at $checkpoint", expectedAttempts, recovered.attempts)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    private fun assertProcessKilledAt(root: File, phase: String, sha: String?, source: File?, checkpoint: String? = null) {
        val signals = File(root, "process_crash_signals").apply { deleteRecursively(); mkdirs() }
        val runToken = UUID.randomUUID().toString().replace("-", "")
        val command = buildString {
            append("am startservice -n de.pulselibre/.FitImportCrashTestService ")
            append("--es ${FitImportCrashTestService.EXTRA_ROOT} ${shellArgument(root.canonicalPath)} ")
            append("--es ${FitImportCrashTestService.EXTRA_PHASE} ${shellArgument(phase)} ")
            if (sha != null) append("--es ${FitImportCrashTestService.EXTRA_SHA} ${shellArgument(sha)} ")
            if (source != null) append("--es ${FitImportCrashTestService.EXTRA_SOURCE} ${shellArgument(source.canonicalPath)} ")
            if (checkpoint != null) append("--es ${FitImportCrashTestService.EXTRA_CHECKPOINT} ${shellArgument(checkpoint)} ")
            append("--es ${FitImportCrashTestService.EXTRA_RUN_TOKEN} $runToken")
        }
        val start = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        val output = ParcelFileDescriptor.AutoCloseInputStream(start).bufferedReader().use { it.readText() }
        assertTrue("Emulator shell could not start $phase child: $output", "Starting service" in output)
        var childPid = -1
        try {
            childPid = awaitStarted(signals, runToken, 30)
            awaitSignal(File(signals, checkpoint ?: phase), File(signals, "failure"), runToken, 60)
            assertTrue("Test must kill a distinct OS process", childPid > 0 && childPid != Process.myPid())
            assertTrue("PID marker must identify this exact child", ownsChild(childPid, runToken, signals))
            Process.killProcess(childPid)
            awaitProcessExit(childPid, runToken, signals)
            childPid = -1
        } finally {
            if (childPid > 0) killOwnedChild(childPid, runToken, signals)
        }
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

    private fun ownsChild(pid: Int, runToken: String, signals: File): Boolean {
        if (pid <= 0 || !ProcessHandleIsAlive(pid)) return false
        val marker = runCatching { File(signals, "started").readText().trim() }.getOrNull() ?: return false
        if (marker != "$runToken|$pid") return false
        val cmdline = runCatching {
            File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8).trimEnd('\u0000')
        }.getOrNull() ?: return false
        return cmdline.startsWith("${ApplicationProvider.getApplicationContext<Context>().packageName}:fitImportCrashTest")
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

    private fun ProcessHandleIsAlive(pid: Int): Boolean = try {
        File("/proc/$pid/stat").let { it.exists() && it.readText().split(' ').getOrNull(2) != "Z" }
    } catch (_: java.io.IOException) { false }

    private fun awaitSignal(signal: File, failure: File, runToken: String, timeoutSeconds: Long) {
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(timeoutSeconds)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) {
                val details = failure.readText()
                error("Crash-test child failed before ${signal.name}: $details")
            }
            if (signal.isFile) {
                check(signal.readText().startsWith("$runToken|")) { "Checkpoint marker belongs to another test run" }
                return
            }
            SystemClock.sleep(25)
        }
        error("Crash-test child did not reach ${signal.name} within ${timeoutSeconds}s")
    }

    private fun shellArgument(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_./-]+"))) { "Unsafe emulator test argument" }
        return value
    }

    private fun contextForDatabase(base: Context, root: File): Context {
        check(root.isDirectory || root.mkdirs())
        return object : android.content.ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: android.database.sqlite.SQLiteDatabase.CursorFactory?) =
            openOrCreateDatabase(name, mode, factory, null)

        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: android.database.sqlite.SQLiteDatabase.CursorFactory?,
            errorHandler: android.database.DatabaseErrorHandler?
        ): android.database.sqlite.SQLiteDatabase = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(
            getDatabasePath(name).absolutePath, factory, errorHandler
        )
        }
    }
}

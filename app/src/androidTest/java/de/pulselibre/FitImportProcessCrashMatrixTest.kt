package de.pulselibre

import android.content.Context
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.ParcelFileDescriptor
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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

        try {
            val start = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                "am start -n de.pulselibre/.FitImportCrashTestActivity " +
                    "--es ${FitImportCrashTestActivity.EXTRA_ROOT} ${shellArgument(root.canonicalPath)} " +
                    "--es ${FitImportCrashTestActivity.EXTRA_SHA} ${shellArgument(saved.sha256)}"
            )
            val startOutput = ParcelFileDescriptor.AutoCloseInputStream(start).bufferedReader().use { it.readText() }
            assertTrue("Emulator shell could not start crash-test activity: $startOutput", "Starting:" in startOutput)
            awaitSignal(File(signals, "started"), File(signals, "failure"), 30)
            childPid = File(signals, "started").readText().trim().toInt()
            awaitSignal(File(signals, "sqlite_committed"), File(signals, "failure"), 60)
            assertTrue("Test must kill a distinct OS process", childPid > 0 && childPid != Process.myPid())

            // The import transaction has returned, but FitImportQueue.process has not written COMPLETED.
            assertEquals("RUNNING 1\n", File(journal, "${saved.sha256}.job").readText())
            Process.killProcess(childPid)
            stopCrashTestPackage()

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
            assertEquals(FitImportQueue.State.COMPLETED, recovered.second.single().state)
            assertArrayEquals(bytes, saved.file.readBytes())
            assertEquals(FitImportQueue.State.COMPLETED,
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
            if (childPid > 0 && childPid != Process.myPid()) {
                Process.killProcess(childPid)
                stopCrashTestPackage()
            }
            root.deleteRecursively()
        }
    }

    @Test fun processDeathAtOriginalQueueClaimAndCompletionBoundariesRecoversWithoutLosingOriginal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val phases = listOf(
            FitImportCrashTestActivity.PHASE_ORIGINAL_PUBLISHED,
            FitImportCrashTestActivity.PHASE_QUEUE_ENQUEUED,
            FitImportCrashTestActivity.PHASE_QUEUE_RUNNING,
            FitImportCrashTestActivity.PHASE_QUEUE_COMPLETED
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
                    FitImportCrashTestActivity.PHASE_ORIGINAL_PUBLISHED -> {
                        File(originals, "$expectedSha.fit").delete()
                        assertProcessKilledAt(root, phase, null, input)
                        val recovered = queue.reconcile(emptySet()).single()
                        assertEquals(expectedSha, recovered.sha256)
                        assertEquals(FitImportQueue.State.PENDING, recovered.state)
                    }
                    FitImportCrashTestActivity.PHASE_QUEUE_ENQUEUED -> {
                        File(originals, "$expectedSha.fit").delete()
                        assertProcessKilledAt(root, phase, null, input)
                        val recovered = queue.reconcile(emptySet()).single()
                        assertEquals(FitImportQueue.State.PENDING, recovered.state)
                    }
                    FitImportCrashTestActivity.PHASE_QUEUE_RUNNING -> {
                        val saved = queue.saveAndEnqueue(bytes)
                        assertProcessKilledAt(root, phase, saved.sha256, null)
                        assertEquals("RUNNING 1\n", File(journal, "${saved.sha256}.job").readText())
                        val recovered = queue.reconcile(emptySet()).single()
                        assertEquals(FitImportQueue.State.PENDING, recovered.state)
                        assertEquals(FitImportQueue.State.COMPLETED, queue.process(saved.sha256) { 0 }.state)
                    }
                    FitImportCrashTestActivity.PHASE_QUEUE_COMPLETED -> {
                        val saved = queue.saveAndEnqueue(bytes)
                        assertProcessKilledAt(root, phase, saved.sha256, null)
                        assertEquals("COMPLETED 1\n", File(journal, "${saved.sha256}.job").readText())
                        assertEquals(FitImportQueue.State.COMPLETED, queue.process(saved.sha256) {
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
            "journal.completed.temp_synced", "journal.completed.renamed", "journal.completed.directory_synced"
        )
        checkpoints.forEach { checkpoint ->
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "fit-sync-crash-").toFile()
            val originals = File(root, "verified_fit")
            val journal = File(root, "fit_import_queue")
            val queue = FitImportQueue(originals, journal)
            val bytes = syntheticMonitoringFit()
            val input = File(root, "source.fit").apply { writeBytes(bytes) }
            val phase = when {
                checkpoint.startsWith("original.") -> FitImportCrashTestActivity.PHASE_ORIGINAL_PUBLISHED
                checkpoint.startsWith("journal.pending.") -> FitImportCrashTestActivity.PHASE_QUEUE_ENQUEUED
                checkpoint.startsWith("journal.running.") -> FitImportCrashTestActivity.PHASE_QUEUE_RUNNING
                else -> FitImportCrashTestActivity.PHASE_QUEUE_COMPLETED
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
                    checkpoint.startsWith("journal.completed.")) {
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
        val command = buildString {
            append("am start -n de.pulselibre/.FitImportCrashTestActivity ")
            append("--es ${FitImportCrashTestActivity.EXTRA_ROOT} ${shellArgument(root.canonicalPath)} ")
            append("--es ${FitImportCrashTestActivity.EXTRA_PHASE} ${shellArgument(phase)} ")
            if (sha != null) append("--es ${FitImportCrashTestActivity.EXTRA_SHA} ${shellArgument(sha)} ")
            if (source != null) append("--es ${FitImportCrashTestActivity.EXTRA_SOURCE} ${shellArgument(source.canonicalPath)} ")
            if (checkpoint != null) append("--es ${FitImportCrashTestActivity.EXTRA_CHECKPOINT} ${shellArgument(checkpoint)}")
        }
        val start = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        val output = ParcelFileDescriptor.AutoCloseInputStream(start).bufferedReader().use { it.readText() }
        assertTrue("Emulator shell could not start $phase child: $output", "Starting:" in output)
        awaitSignal(File(signals, "started"), File(signals, "failure"), 30)
        val childPid = File(signals, "started").readText().trim().toInt()
        try {
            awaitSignal(File(signals, checkpoint ?: phase), File(signals, "failure"), 60)
            assertTrue("Test must kill a distinct OS process", childPid > 0 && childPid != Process.myPid())
            Process.killProcess(childPid)
            stopCrashTestPackage()
            val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(10)
            while (SystemClock.elapsedRealtime() < deadline && ProcessHandleIsAlive(childPid)) SystemClock.sleep(25)
            assertTrue("Child process must exit after SIGKILL", !ProcessHandleIsAlive(childPid))
        } finally {
            if (childPid > 0 && childPid != Process.myPid()) {
                Process.killProcess(childPid)
                stopCrashTestPackage()
            }
        }
    }

    private fun stopCrashTestPackage() {
        val stop = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("am force-stop de.pulselibre")
        stop.close()
    }

    private fun ProcessHandleIsAlive(pid: Int): Boolean =
        File("/proc/$pid/stat").let { it.exists() && it.readText().split(' ').getOrNull(2) != "Z" }

    private fun awaitSignal(signal: File, failure: File, timeoutSeconds: Long) {
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(timeoutSeconds)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) error("Crash-test child failed before ${signal.name}: ${failure.readText()}")
            if (signal.isFile) return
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

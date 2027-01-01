package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import de.pulselibre.activities.ActivityMigrationWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Independent P0 review probes for PR #1476 (FIT queue worker stale active-generation loop).
 * Synthetic isolated databases/files only; no device/S25 data.
 */
@RunWith(AndroidJUnit4::class)
class FitWorkerIndependentReviewInstrumentedTest {
    private class IsolatedContext(
        private val base: Context, val root: File, private val prefix: String
    ) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "${prefix}_$name"; names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-worker-review-").toFile()
        return IsolatedContext(base, root, "fit-worker-review-${UUID.randomUUID()}-")
    }

    private fun syntheticFit(bpm: Int = 72, at: Long = 1_700_000_000L): ByteArray {
        val data = byteArrayOf(
            0x40, 0, 0, 20, 0, 2,
            253.toByte(), 4, 0x86.toByte(),
            3, 1, 2,
            0
        ) + byteArrayOf(
            0x10, 0x27, 0, 0x10, bpm.toByte()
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

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun awaitMaintenanceIdle() {
        val deadline = android.os.SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(30)
        while ((PendingRestoreRecovery.isRunning || DashboardWorkerWatch.isMaintenanceBusy() ||
                RestoreQuiescenceGate.isExclusive()) &&
            android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(100L)
        assertTrue("maintenance did not become idle",
            !PendingRestoreRecovery.isRunning && !DashboardWorkerWatch.isMaintenanceBusy() && !RestoreQuiescenceGate.isExclusive())
    }

    private val oldDecoder = "16"
    private val oldProfile = "21.222.0"

    private data class StaleSource(
        val bytes: ByteArray,
        val sha: String,
        val oldGeneration: String,
        val originals: File,
        val journal: File,
        val queue: FitImportQueue
    )

    private fun seedOldDatabaseSource(context: IsolatedContext, bytes: ByteArray, sha: String) {
        val oldGen = FitDecoderGeneration.id(sha, oldDecoder, oldProfile)
        CirqaDatabase(context).use { database ->
            database.ensureHistoricalStoreCopied()
            val db = database.writableDatabase
            db.execSQL(
                """INSERT OR REPLACE INTO fit_sources(source_sha256, file_bytes, relative_path, validated_at_ms,
                    decoder_version, profile_version) VALUES(?, ?, ?, 1, ?, ?)""",
                arrayOf<Any?>(sha, bytes.size, "verified_fit/$sha.fit", oldDecoder, oldProfile)
            )
            db.execSQL(
                """INSERT OR REPLACE INTO fit_decoder_generations(generation_id, source_sha256, decoder_version,
                    profile_version, output_digest, output_count, decoded_field_count, completed_at_ms)
                   VALUES(?, ?, ?, ?, ?, 0, 0, 1)""",
                arrayOf<Any?>(oldGen, sha, oldDecoder, oldProfile, "0".repeat(64))
            )
            db.execSQL("INSERT OR REPLACE INTO fit_active_generations(source_sha256, generation_id) VALUES(?, ?)",
                arrayOf<Any?>(sha, oldGen))
        }
    }

    private fun seedStaleSource(
        context: IsolatedContext,
        bytes: ByteArray = syntheticFit(),
        jobState: String = "COMPLETE",
        oldActive: Boolean = true
    ): StaleSource {
        val originals = File(context.filesDir, "verified_fit")
        val journal = File(context.filesDir, "fit_import_queue")
        val queue = FitImportQueue(originals, journal)
        val saved = queue.saveAndEnqueue(bytes, decoderVersion = oldDecoder, profileVersion = oldProfile)
        val sha = saved.sha256
        val oldGen = FitDecoderGeneration.id(sha, oldDecoder, oldProfile)
        if (jobState == "RUNNING") {
            File(journal, "$sha.job").writeText(
                "v2|RUNNING|1|0|$oldDecoder|$oldProfile|${FitImportQueue.SOURCE_IDENTITY}|-\n"
            )
        } else {
            // COMPLETE under the old target without touching the database.
            assertEquals(FitImportQueue.State.COMPLETE, queue.process(sha) { 1 }.state)
        }
        seedOldDatabaseSource(context, bytes, sha)
        if (!oldActive) {
            CirqaDatabase(context).use { database ->
                database.writableDatabase.execSQL("DELETE FROM fit_active_generations WHERE source_sha256=?", arrayOf(sha))
            }
        }
        return StaleSource(bytes, sha, oldGen, originals, journal, queue)
    }

    private fun activeGenerationIds(context: Context, sha: String): List<String> = CirqaDatabase(context).use { database ->
        database.readableDatabase.rawQuery(
            "SELECT generation_id FROM fit_active_generations WHERE source_sha256=?", arrayOf(sha)
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    private fun activeSources(context: Context): Set<String> = CirqaDatabase(context).use { database ->
        database.fitSourcesWithActiveGeneration(
            FitHistoricalObservations.DECODER_VERSION, FitHistoricalObservations.PROFILE_VERSION
        )
    }

    private fun currentGeneration(sha: String): String = FitDecoderGeneration.id(
        sha, FitHistoricalObservations.DECODER_VERSION, FitHistoricalObservations.PROFILE_VERSION
    )

    private fun scheduledFitWork(base: Context): List<WorkInfo> =
        WorkManager.getInstance(base).getWorkInfosForUniqueWork(FitImportQueueWork.UNIQUE_WORK)
            .get(10, TimeUnit.SECONDS)

    private fun cancelFitWork(base: Context) {
        val wm = WorkManager.getInstance(base)
        wm.cancelUniqueWork(FitImportQueueWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
        wm.cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
    }

    private fun runWorker(context: Context): ListenableWorker.Result {
        awaitMaintenanceIdle()
        val worker = TestListenableWorkerBuilder<FitImportQueueWorker>(context).build()
        return worker.doWork()
    }

    @Test fun stalePointerLoopReproducerAndFixUnchanged() {
        val context = isolated()
        val base = ApplicationProvider.getApplicationContext<Context>()
        try {
            cancelFitWork(base)
            awaitMaintenanceIdle()
            val stale = seedStaleSource(context)
            val before = activeGenerationIds(context, stale.sha)
            assertEquals(listOf(stale.oldGeneration), before)
            assertTrue("original file exists before worker", File(stale.originals, "${stale.sha}.fit").isFile)

            val result = runWorker(context)
            assertEquals(ListenableWorker.Result.success(), result)
            WorkManager.getInstance(base).cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)

            val activeNow = activeSources(context)
            val activeGen = activeGenerationIds(context, stale.sha)
            val journalState = stale.queue.reconcile(activeNow).single().state
            val scheduled = scheduledFitWork(base)
            val original = File(stale.originals, "${stale.sha}.fit")
            println("REVIEW_1476 reproducer sha=${stale.sha} activeSources=$activeNow activeGen=$activeGen " +
                "journal=$journalState scheduled=${scheduled.map { it.state }} original=${original.isFile} originalBytes=${original.length()}")
            assertEquals("validated current generation must be active", setOf(stale.sha), activeNow)
            assertEquals(listOf(currentGeneration(stale.sha)), activeGen)
            assertEquals(FitImportQueue.State.COMPLETE, journalState)
            assertTrue("original must not be lost", original.isFile)
            assertTrue(original.readBytes().contentEquals(stale.bytes))
            assertTrue("no 2-second follow-up after activation: $scheduled",
                scheduled.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING ||
                    it.state == WorkInfo.State.BLOCKED })

            // Second pass (fresh helper/queue equivalent) is idempotent and schedules nothing.
            val second = runWorker(context)
            assertEquals(ListenableWorker.Result.success(), second)
            WorkManager.getInstance(base).cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            val afterSecond = scheduledFitWork(base)
            println("REVIEW_1476 reproducer secondPass activeGen=${activeGenerationIds(context, stale.sha)} scheduled=${afterSecond.map { it.state }}")
            assertEquals(listOf(currentGeneration(stale.sha)), activeGenerationIds(context, stale.sha))
            assertEquals(FitImportQueue.State.COMPLETE, stale.queue.reconcile(activeSources(context)).single().state)
            assertTrue("second pass must not schedule follow-up: $afterSecond",
                afterSecond.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING ||
                    it.state == WorkInfo.State.BLOCKED })
        } finally {
            cancelFitWork(base)
            context.cleanup()
        }
    }

    @Test fun abortedRunningJournalResumesAndActivatesValidatedCurrentGeneration() {
        val context = isolated()
        val base = ApplicationProvider.getApplicationContext<Context>()
        try {
            cancelFitWork(base)
            awaitMaintenanceIdle()
            val stale = seedStaleSource(context, jobState = "RUNNING")
            val result = runWorker(context)
            assertEquals(ListenableWorker.Result.success(), result)
            WorkManager.getInstance(base).cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            val activeNow = activeSources(context)
            val scheduled = scheduledFitWork(base)
            println("REVIEW_1476 abortedRunning activeSources=$activeNow scheduled=${scheduled.map { it.state }}")
            assertEquals(setOf(stale.sha), activeNow)
            assertEquals(listOf(currentGeneration(stale.sha)), activeGenerationIds(context, stale.sha))
            assertEquals(FitImportQueue.State.COMPLETE, stale.queue.reconcile(activeNow).single().state)
            assertTrue(File(stale.originals, "${stale.sha}.fit").readBytes().contentEquals(stale.bytes))
            assertTrue(scheduled.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING ||
                it.state == WorkInfo.State.BLOCKED })
        } finally {
            cancelFitWork(base)
            context.cleanup()
        }
    }

    @Test fun invalidOrPartialCurrentGenerationIsNeverActivatedAndNecessaryFollowUpRemains() {
        val context = isolated()
        val base = ApplicationProvider.getApplicationContext<Context>()
        try {
            cancelFitWork(base)
            awaitMaintenanceIdle()
            val stale = seedStaleSource(context, syntheticFit(bpm = 71))
            val badBytes = syntheticFit(bpm = 79)
            val originals = File(context.filesDir, "verified_fit")
            val journal = File(context.filesDir, "fit_import_queue")
            val queue = FitImportQueue(originals, journal)
            val savedBad = queue.saveAndEnqueue(badBytes)
            val badSha = savedBad.sha256
            val badOldGen = FitDecoderGeneration.id(badSha, oldDecoder, oldProfile)
            val badCurrent = currentGeneration(badSha)
            CirqaDatabase(context).use { database ->
                val db = database.writableDatabase
                db.execSQL(
                    """INSERT INTO fit_sources(source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                       VALUES(?, ?, ?, 1, ?, ?)""",
                    arrayOf<Any?>(badSha, badBytes.size, "verified_fit/$badSha.fit", oldDecoder, oldProfile)
                )
                db.execSQL(
                    """INSERT INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version,
                        output_digest, output_count, decoded_field_count, completed_at_ms)
                       VALUES(?, ?, ?, ?, ?, 0, 0, 1)""",
                    arrayOf<Any?>(badOldGen, badSha, oldDecoder, oldProfile, "0".repeat(64))
                )
                db.execSQL("INSERT INTO fit_active_generations(source_sha256, generation_id) VALUES(?, ?)",
                    arrayOf<Any?>(badSha, badOldGen))
                // A partial/corrupt current-target generation: count 0 and bogus digest while the source has one row.
                db.execSQL(
                    """INSERT INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version,
                        output_digest, output_count, decoded_field_count, completed_at_ms)
                       VALUES(?, ?, ?, ?, ?, 0, 0, 1)""",
                    arrayOf<Any?>(badCurrent, badSha, FitHistoricalObservations.DECODER_VERSION,
                        FitHistoricalObservations.PROFILE_VERSION, "f".repeat(64))
                )
            }
            val result = runWorker(context)
            assertEquals(ListenableWorker.Result.success(), result)
            WorkManager.getInstance(base).cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            val activeNow = activeSources(context)
            val badActive = activeGenerationIds(context, badSha)
            val scheduled = scheduledFitWork(base)
            val badJournal = queue.reconcile(activeNow).first { it.sha256 == badSha }.state
            println("REVIEW_1476 failureCase staleActive=$activeNow badActive=$badActive badJournal=$badJournal scheduled=${scheduled.map { it.state }}")
            assertEquals("valid stale source remains activatable", setOf(stale.sha), activeNow)
            assertEquals("invalid current generation must not become active", listOf(badOldGen), badActive)
            assertFalse("invalid generation source must not be COMPLETE", badJournal == FitImportQueue.State.COMPLETE)
            assertTrue("retry follow-up must be scheduled for failed job", scheduled.any {
                it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED
            })
            assertTrue(File(originals, "$badSha.fit").readBytes().contentEquals(badBytes))
            assertTrue(File(originals, "${stale.sha}.fit").readBytes().contentEquals(stale.bytes))

            // Make the RETRY due and run again: the invalid generation must still never be activated.
            cancelFitWork(base)
            queue.reconcile(activeSources(context), nowEpochMillis = Long.MAX_VALUE)
            awaitMaintenanceIdle()
            val retryResult = runWorker(context)
            assertEquals(ListenableWorker.Result.success(), retryResult)
            WorkManager.getInstance(base).cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            val retryScheduled = scheduledFitWork(base)
            println("REVIEW_1476 failureCase retry active=${activeSources(context)} badActive=${activeGenerationIds(context, badSha)} scheduled=${retryScheduled.map { it.state }}")
            assertEquals(listOf(badOldGen), activeGenerationIds(context, badSha))
            assertEquals(setOf(stale.sha), activeSources(context))
            assertTrue("retry follow-up remains scheduled", retryScheduled.any {
                it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED
            })
            assertTrue(File(originals, "$badSha.fit").readBytes().contentEquals(badBytes))
        } finally {
            cancelFitWork(base)
            context.cleanup()
        }
    }

    @Test fun multipleStaleSourcesAndConcurrentQueueImportConvergeWithoutLoss() {
        val context = isolated()
        val base = ApplicationProvider.getApplicationContext<Context>()
        val workerThread = AtomicReference<Thread?>()
        try {
            cancelFitWork(base)
            awaitMaintenanceIdle()
            val first = seedStaleSource(context, syntheticFit(bpm = 68))
            val secondBytes = syntheticFit(bpm = 74)
            val secondQueue = FitImportQueue(File(context.filesDir, "verified_fit"), File(context.filesDir, "fit_import_queue"))
            val savedSecond = secondQueue.saveAndEnqueue(secondBytes, decoderVersion = oldDecoder, profileVersion = oldProfile)
            val secondSha = savedSecond.sha256
            seedOldDatabaseSource(context, secondBytes, secondSha)

            // Another queue client starts a direct import of the same source and holds the queue's worker lock.
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val directResult = AtomicReference<FitImportQueue.Job?>()
            val directFailure = AtomicReference<Throwable?>()
            val direct = Thread {
                try {
                    directResult.set(secondQueue.process(secondSha) { file ->
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        CirqaDatabase(context).use { database ->
                            checkNotNull(CirqaFitBackfill.importVerifiedFile(file, database, "cirqa-fit"))
                        }
                    })
                } catch (t: Throwable) { directFailure.set(t) }
            }.apply { start() }
            assertTrue("direct import must hold the queue lock", entered.await(5, TimeUnit.SECONDS))

            val workerResult = AtomicReference<ListenableWorker.Result?>()
            val workerFailure = AtomicReference<Throwable?>()
            val worker = Thread {
                try { workerResult.set(runWorker(context)) } catch (t: Throwable) { workerFailure.set(t) }
            }.apply { name = "review-worker-call"; start() }
            workerThread.set(worker)

            // Wait until maintenance is busy (worker is waiting for the queue lock) before releasing the direct import.
            val busyDeadline = System.currentTimeMillis() + 5_000L
            while (!DashboardWorkerWatch.isMaintenanceBusy() && System.currentTimeMillis() < busyDeadline) Thread.sleep(10L)
            release.countDown()
            direct.join(15_000L)
            worker.join(15_000L)
            WorkManager.getInstance(base).cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            assertFalse("direct import failed: ${directFailure.get()}", directFailure.get() != null)
            assertFalse("worker call failed: ${workerFailure.get()}", workerFailure.get() != null)
            val activeNow = activeSources(context)
            val scheduled = scheduledFitWork(base)
            println("REVIEW_1476 concurrent direct=${directResult.get()?.state} worker=$workerResult active=$activeNow " +
                "firstActive=${activeGenerationIds(context, first.sha)} secondActive=${activeGenerationIds(context, secondSha)} scheduled=${scheduled.map { it.state }}")
            assertEquals(setOf(first.sha, secondSha), activeNow)
            assertEquals(listOf(currentGeneration(first.sha)), activeGenerationIds(context, first.sha))
            assertEquals(listOf(currentGeneration(secondSha)), activeGenerationIds(context, secondSha))
            assertEquals(FitImportQueue.State.COMPLETE, secondQueue.reconcile(activeNow).first { it.sha256 == secondSha }.state)
            assertEquals(FitImportQueue.State.COMPLETE, first.queue.reconcile(activeNow).first { it.sha256 == first.sha }.state)
            assertTrue(File(first.originals, "${first.sha}.fit").readBytes().contentEquals(first.bytes))
            assertTrue(File(File(context.filesDir, "verified_fit"), "$secondSha.fit").readBytes().contentEquals(secondBytes))
            assertTrue("all activatable sources completed, no 2s loop follow-up: $scheduled",
                scheduled.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING ||
                    it.state == WorkInfo.State.BLOCKED })
        } finally {
            if (workerThread.get()?.isAlive == true) workerThread.get()!!.interrupt()
            cancelFitWork(base)
            context.cleanup()
        }
    }

    @Test fun concurrentQueueWorkersImportAtMostOnceAndRetainOriginal() {
        val context = isolated()
        val originals = File(context.filesDir, "verified_fit")
        val journal = File(context.filesDir, "fit_import_queue")
        val queue = FitImportQueue(originals, journal)
        val bytes = syntheticFit(bpm = 77)
        val saved = queue.saveAndEnqueue(bytes)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val errors = AtomicReference<Throwable?>()
        val results = java.util.concurrent.CopyOnWriteArrayList<FitImportQueue.Job>()
        try {
            val threads = (1..2).map { index ->
                Thread {
                    try {
                        val job = queue.process(saved.sha256) {
                            calls.incrementAndGet()
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                            1
                        }
                        results += job
                    } catch (t: Throwable) { errors.set(t) }
                }.apply { name = "review-import-$index"; start() }
            }
            assertTrue("one importer must reach commit hook", entered.await(5, TimeUnit.SECONDS))
            Thread.sleep(150L)
            release.countDown()
            threads.forEach { it.join(15_000L) }
            println("REVIEW_1476 queueConcurrent calls=${calls.get()} results=${results.map { it.state }} error=${errors.get()}")
            assertEquals("only one concurrent worker may execute the import", 1, calls.get())
            assertTrue("no error: ${errors.get()}", errors.get() == null)
            assertTrue(results.all { it.state == FitImportQueue.State.COMPLETE })
            assertEquals(FitImportQueue.State.COMPLETE, queue.reconcile(setOf(saved.sha256)).single().state)
            assertTrue(File(originals, "${saved.sha256}.fit").readBytes().contentEquals(bytes))
        } finally {
            release.countDown()
            context.cleanup()
        }
    }

    @Test fun malformedOldOriginalIsRejectedWithoutActivatingAnything() {
        val context = isolated()
        val originals = File(context.filesDir, "verified_fit")
        val journal = File(context.filesDir, "fit_import_queue")
        val queue = FitImportQueue(originals, journal)
        val valid = syntheticFit(bpm = 66)
        val saved = queue.saveAndEnqueue(valid)
        val sha = saved.sha256
        // Simulates a damaged/corrupt verified original present in the queue after publication.
        val bytes = valid.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x5A).toByte() }
        File(originals, "$sha.fit").writeBytes(bytes)
        val oldGen = FitDecoderGeneration.id(sha, oldDecoder, oldProfile)
        CirqaDatabase(context).use { database ->
            database.ensureHistoricalStoreCopied()
            val db = database.writableDatabase
            db.execSQL("INSERT INTO fit_sources(source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version) VALUES(?,?,?,1,?,?)",
                arrayOf<Any?>(sha, valid.size, "verified_fit/$sha.fit", oldDecoder, oldProfile))
            db.execSQL("INSERT INTO fit_decoder_generations(generation_id, source_sha256, decoder_version, profile_version, output_digest, output_count, decoded_field_count, completed_at_ms) VALUES(?,?,?,?,?,0,0,1)",
                arrayOf<Any?>(oldGen, sha, oldDecoder, oldProfile, "0".repeat(64)))
            db.execSQL("INSERT INTO fit_active_generations(source_sha256, generation_id) VALUES(?,?)", arrayOf<Any?>(sha, oldGen))
        }
        try {
            val result = runWorker(context)
            val journalState = queue.reconcile(emptySet()).first { it.sha256 == sha }.state
            println("REVIEW_1476 malformed result=$result active=${activeGenerationIds(context, sha)} journal=$journalState")
            assertEquals("no new generation may be active", listOf(oldGen), activeGenerationIds(context, sha))
            assertEquals(FitImportQueue.State.INVALID, journalState)
            assertTrue(File(originals, "$sha.fit").readBytes().contentEquals(bytes))
        } finally {
            ApplicationProvider.getApplicationContext<Context>().let {
                WorkManager.getInstance(it).cancelUniqueWork(FitImportQueueWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
                WorkManager.getInstance(it).cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            }
            context.cleanup()
        }
    }
}

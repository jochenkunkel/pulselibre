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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * P0 regression: a queue job whose active FIT generation still points at an older decoder/profile target must not
 * keep the durable follow-up worker alive every 2 seconds. Synthetic isolated database/files only; no hardware.
 */
@RunWith(AndroidJUnit4::class)
class FitImportQueueWorkerRequeueInstrumentedTest {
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
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                         errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun syntheticHeartRateFit(): ByteArray {
        val data = byteArrayOf(
            0x40, 0, 0, 20, 0, 2,
            253.toByte(), 4, 0x86.toByte(),
            3, 1, 2,
            0
        ) + byteArrayOf(0x10, 0x27, 0, 0x10, 72)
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
        assertTrue("maintenance did not become idle", !PendingRestoreRecovery.isRunning &&
            !DashboardWorkerWatch.isMaintenanceBusy() && !RestoreQuiescenceGate.isExclusive())
    }

    @Test fun staleActiveGenerationIsActivatedAndDoesNotLoopTheWorkerForever() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-worker-requeue-").toFile()
        val context = IsolatedContext(base, root, "fit-worker-requeue-${UUID.randomUUID()}-")
        val wm = WorkManager.getInstance(base)
        try {
            wm.cancelUniqueWork(FitImportQueueWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            wm.cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)

            val fit = syntheticHeartRateFit()
            val sha = sha256(fit)
            val originals = File(context.filesDir, "verified_fit")
            val journal = File(context.filesDir, "fit_import_queue")
            val queue = FitImportQueue(originals, journal)
            val saved = queue.saveAndEnqueue(fit, decoderVersion = "16", profileVersion = "21.222.0")
            assertEquals(sha, saved.sha256)

            // A source already has an old active generation from an older decoder/profile target.
            val oldGeneration = FitDecoderGeneration.id(sha, "16", "21.222.0")
            CirqaDatabase(context).use { database ->
                // Complete the one-time legacy-store marker before seeding generated FIT rows; otherwise a later
                // helper opening verifies source=0 legacy counts against these synthetic target rows.
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                db.execSQL("""INSERT INTO fit_sources(source_sha256, file_bytes, relative_path, validated_at_ms,
                    decoder_version, profile_version) VALUES(?, ?, ?, 1, '16', '21.222.0')""",
                    arrayOf<Any?>(sha, fit.size, "verified_fit/$sha.fit"))
                db.execSQL("""INSERT INTO fit_decoder_generations(generation_id, source_sha256, decoder_version,
                    profile_version, output_digest, output_count, decoded_field_count, completed_at_ms)
                    VALUES(?, ?, '16', '21.222.0', ?, 0, 0, 1)""", arrayOf<Any?>(oldGeneration, sha, "0".repeat(64)))
                db.execSQL("INSERT INTO fit_active_generations(source_sha256, generation_id) VALUES(?, ?)",
                    arrayOf<Any?>(sha, oldGeneration))
            }
            // The journal says COMPLETE with the old target, which reconcile turns into PENDING because the
            // active generation still matches only the old decoder/profile target.
            assertEquals(FitImportQueue.State.COMPLETE, queue.process(sha) { 1 }.state)

            awaitMaintenanceIdle()
            val worker = TestListenableWorkerBuilder<FitImportQueueWorker>(context).build()
            val first = worker.doWork()
            assertEquals("worker result", ListenableWorker.Result.success(), first)
            wm.cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)

            // Fixed behavior: the freshly committed current generation is activated, the job becomes COMPLETE and
            // the 2-second follow-up loop stops.
            CirqaDatabase(context).use { database ->
                assertEquals("active source must use the current decoder/profile generation",
                    setOf(sha), database.fitSourcesWithActiveGeneration(
                        FitHistoricalObservations.DECODER_VERSION, FitHistoricalObservations.PROFILE_VERSION))
                val activeGeneration = database.readableDatabase.rawQuery(
                    "SELECT generation_id FROM fit_active_generations WHERE source_sha256=?", arrayOf(sha)
                ).use { assertTrue(it.moveToFirst()); it.getString(0) }
                assertEquals(FitDecoderGeneration.id(sha,
                    FitHistoricalObservations.DECODER_VERSION, FitHistoricalObservations.PROFILE_VERSION),
                    activeGeneration)
            }
            val reopenedQueue = FitImportQueue(originals, journal)
            val activeNow = CirqaDatabase(context).use {
                it.fitSourcesWithActiveGeneration(FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION)
            }
            assertEquals(FitImportQueue.State.COMPLETE, reopenedQueue.reconcile(activeNow).single().state)
            val scheduled = wm.getWorkInfosForUniqueWork(FitImportQueueWork.UNIQUE_WORK).get(10, TimeUnit.SECONDS)
            assertTrue("no 2-second fit follow-up after activation: $scheduled",
                scheduled.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING ||
                    it.state == WorkInfo.State.BLOCKED })

            // A second worker pass (fresh helper/queue, process restart equivalent) is an idempotent no-op and
            // also schedules no follow-up.
            awaitMaintenanceIdle()
            val second = TestListenableWorkerBuilder<FitImportQueueWorker>(context).build().doWork()
            assertEquals(ListenableWorker.Result.success(), second)
            wm.cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            val scheduledAfterSecond = wm.getWorkInfosForUniqueWork(FitImportQueueWork.UNIQUE_WORK)
                .get(10, TimeUnit.SECONDS)
            assertTrue("second pass must not schedule a fit follow-up: $scheduledAfterSecond",
                scheduledAfterSecond.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING ||
                    it.state == WorkInfo.State.BLOCKED })
            assertEquals(FitImportQueue.State.COMPLETE, reopenedQueue.reconcile(activeNow).single().state)
        } finally {
            wm.cancelUniqueWork(FitImportQueueWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            wm.cancelUniqueWork(ActivityMigrationWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            context.cleanup()
        }
    }
}

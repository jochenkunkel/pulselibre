package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opt-in software-path trace for live event persistence while an FIT queue job is RUNNING and paused after decode,
 * immediately before opening the historical SQLite transaction. It deliberately does not claim BLE receive,
 * rendering, or contention during an active SQLite write. Pass `-e perfLiveImport true` to run it.
 */
@RunWith(AndroidJUnit4::class)
class LiveImportPipelineBenchmarkTest {
    @Test fun liveEventPersistenceDuringPausedFitQueueImport() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("perfLiveImport") == "true")
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "live-import-trace-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(root, "verified_fit")
        val queue = FitImportQueue(originals, File(root, "fit_import_queue"))
        val enqueueStarted = SystemClock.elapsedRealtimeNanos()
        val job = queue.saveAndEnqueue(syntheticHeartRateFit())
        val enqueueNanos = SystemClock.elapsedRealtimeNanos() - enqueueStarted
        val decodedBeforeCommit = CountDownLatch(1)
        val allowFitCommit = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val fitStarted = SystemClock.elapsedRealtimeNanos()
            val cpuBefore = Process.getElapsedCpuTime()
            val import = worker.submit<FitImportQueue.Job> {
                queue.process(job.sha256) { original ->
                    CirqaDatabase(context).use { database ->
                        checkNotNull(CirqaFitBackfill.importVerifiedFile(
                            original,
                            database,
                            "w001-live-import-trace",
                            onBeforeSqliteCommit = {
                                decodedBeforeCommit.countDown()
                                check(allowFitCommit.await(30, TimeUnit.SECONDS)) {
                                    "Timed out waiting to release FIT transaction"
                                }
                            }
                        ))
                    }
                }
            }

            assertTrue("FIT worker did not reach the pre-transaction barrier",
                decodedBeforeCommit.await(30, TimeUnit.SECONDS))
            val liveAt = Instant.now().toString()
            val pssBeforeKb = Debug.getPss()
            val liveStarted = SystemClock.elapsedRealtimeNanos()
            val liveCpuBefore = Process.getElapsedCpuTime()
            assertTrue(CirqaLocalLog(context).append("reading", mapOf(
                "service" to 6,
                "received_at_utc" to liveAt,
                "bpm" to 72
            )))
            val liveWallNanos = SystemClock.elapsedRealtimeNanos() - liveStarted
            val liveCpuMs = Process.getElapsedCpuTime() - liveCpuBefore
            val pssAfterKb = Debug.getPss()
            CirqaDatabase(context).use { database ->
                assertEquals("live event must be committed while FIT decode is paused", 1L, database.eventCount())
                assertEquals("FIT generation must not be active before the held transaction",
                    0, database.fitSourcesWithActiveGeneration(
                        FitHistoricalObservations.DECODER_VERSION,
                        FitHistoricalObservations.PROFILE_VERSION
                    ).size)
            }

            allowFitCommit.countDown()
            assertEquals(FitImportQueue.State.COMPLETE, import.get(30, TimeUnit.SECONDS).state)
            val fitWallNanos = SystemClock.elapsedRealtimeNanos() - fitStarted
            val fitCpuMs = Process.getElapsedCpuTime() - cpuBefore
            CirqaDatabase(context).use { database ->
                assertEquals(1L, database.eventCount())
                assertEquals(setOf(job.sha256), database.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ))
                assertEquals(1, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations", null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
            assertTrue("Verified FIT original must remain durable", File(originals, "${job.sha256}.fit").isFile)
            val dbBytes = root.walkTopDown().filter { it.isFile && it.name.endsWith(".db") }.sumOf { it.length() }
            Log.i(TAG, "status=OK api=${Build.VERSION.SDK_INT} fixture=one_synthetic_fit " +
                "queue_enqueue_ms=${ms(enqueueNanos)} live_append_while_import_paused_ms=${ms(liveWallNanos)} " +
                "live_append_cpu_ms=$liveCpuMs live_pss_before_kb=$pssBeforeKb live_pss_after_kb=$pssAfterKb " +
                "fit_queue_to_complete_ms=${ms(fitWallNanos)} fit_cpu_ms=$fitCpuMs db_bytes=$dbBytes " +
                "integrity=one_live_event_one_active_generation_one_observation original_retained=true " +
                "scope=software_path_no_ble_no_render_pre_transaction_pause=true")
        } finally {
            allowFitCommit.countDown()
            worker.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test fun smallFitQueueBatchThroughput() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("perfPipelineBatch") == "true")
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-queue-batch-trace-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(root, "verified_fit")
        val queue = FitImportQueue(originals, File(root, "fit_import_queue"))
        val cpuBefore = Process.getElapsedCpuTime()
        val batchStarted = SystemClock.elapsedRealtimeNanos()
        try {
            val jobs = (0 until BATCH_SIZE).map { index ->
                val saved = queue.saveAndEnqueue(syntheticHeartRateFit(70 + index))
                val started = SystemClock.elapsedRealtimeNanos()
                val completed = queue.process(saved.sha256) { original ->
                    CirqaDatabase(context).use { database ->
                        checkNotNull(CirqaFitBackfill.importVerifiedFile(
                            original, database, "w001-fit-queue-batch"
                        ))
                    }
                }
                assertEquals("each unique fixture must import once", FitImportQueue.State.COMPLETE, completed.state)
                assertTrue("verified original must remain after completion",
                    File(originals, "${saved.sha256}.fit").isFile)
                QueueSample(index, SystemClock.elapsedRealtimeNanos() - started, saved.sha256)
            }
            val batchNanos = SystemClock.elapsedRealtimeNanos() - batchStarted
            val cpuMs = Process.getElapsedCpuTime() - cpuBefore
            assertEquals("fixtures must have unique content hashes", BATCH_SIZE, jobs.map { it.sha256 }.toSet().size)
            CirqaDatabase(context).use { database ->
                assertEquals("every source must have one active decoder generation", BATCH_SIZE,
                    database.fitSourcesWithActiveGeneration(
                        FitHistoricalObservations.DECODER_VERSION,
                        FitHistoricalObservations.PROFILE_VERSION
                    ).size)
                assertEquals("one observation per source must be active", BATCH_SIZE,
                    database.readableDatabase.rawQuery(
                        "SELECT COUNT(*) FROM observations", null
                    ).use { it.moveToFirst(); it.getInt(0) })
            }
            val sorted = jobs.map { it.wallNanos }.sorted()
            val median = sorted[sorted.size / 2]
            val pssKb = Debug.getPss()
            val dbBytes = root.walkTopDown().filter { it.isFile && it.name.endsWith(".db") }.sumOf { it.length() }
            jobs.forEach { sample ->
                Log.i(BATCH_TAG, "sample index=${sample.index} queue_to_complete_ms=${ms(sample.wallNanos)}")
            }
            Log.i(BATCH_TAG, "status=OK api=${Build.VERSION.SDK_INT} fixtures=$BATCH_SIZE " +
                "batch_wall_ms=${ms(batchNanos)} median_queue_to_complete_ms=${ms(median)} " +
                "min_queue_to_complete_ms=${ms(sorted.first())} max_queue_to_complete_ms=${ms(sorted.last())} " +
                "cpu_ms=$cpuMs pss_after_kb=$pssKb db_bytes=$dbBytes " +
                "integrity=unique_originals_and_hashes_active_generations_observations=$BATCH_SIZE " +
                "scope=synthetic_serial_queue_no_ble_no_live_no_render")
        } finally {
            root.deleteRecursively()
        }
    }

    private fun syntheticHeartRateFit(bpm: Int = 72): ByteArray {
        val data = byteArrayOf(
            0x40, 0, 0, 20, 0, 2,
            253.toByte(), 4, 0x86.toByte(),
            3, 1, 2,
            0
        ) + byteArrayOf(0x10, 0x27, 0, 0x10, bpm.toByte())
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

    private fun isolatedContext(base: Context, root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: android.database.DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun ms(nanos: Long): String = "%.3f".format(java.util.Locale.ROOT, nanos / 1_000_000.0)

    companion object {
        private const val TAG = "W001_LIVE_IMPORT"
        private const val BATCH_TAG = "W001_FIT_BATCH"
        private const val BATCH_SIZE = 5
    }

    private data class QueueSample(val index: Int, val wallNanos: Long, val sha256: String)
}

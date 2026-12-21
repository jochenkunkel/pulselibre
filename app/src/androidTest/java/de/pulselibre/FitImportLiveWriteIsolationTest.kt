package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Proves live persistence survives both the pre-transaction FIT phase and actual SQLite writer contention. */
@RunWith(AndroidJUnit4::class)
class FitImportLiveWriteIsolationTest {
    @Test fun liveEventCommitsWhileVerifiedFitImportIsPausedAfterDecodeBeforeSqliteTransaction() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-live-write-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(root, "verified_fit")
        val queue = FitImportQueue(originals, File(root, "fit_import_queue"))
        val fit = syntheticHeartRateFit()
        val saved = queue.saveAndEnqueue(fit)
        val decodedBeforeCommit = CountDownLatch(1)
        val allowFitCommit = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()

        try {
            val import = worker.submit<FitImportQueue.Job> {
                queue.process(saved.sha256) { original ->
                    CirqaDatabase(context).use { database ->
                        checkNotNull(CirqaFitBackfill.importVerifiedFile(
                            original,
                            database,
                            "live-write-isolation-test",
                            onBeforeSqliteCommit = {
                                decodedBeforeCommit.countDown()
                                check(allowFitCommit.await(10, TimeUnit.SECONDS)) {
                                    "Timed out waiting to release FIT commit"
                                }
                            }
                        ))
                    }
                }
            }

            assertTrue("FIT decode must finish and reach its SQLite commit boundary",
                decodedBeforeCommit.await(10, TimeUnit.SECONDS))

            // This uses the production live event persistence path and an independent SQLite helper.
            // It must complete while the historical worker is still held before opening its write transaction.
            val liveAt = java.time.Instant.now().toString()
            assertTrue(CirqaLocalLog(context).append("reading", mapOf(
                "service" to 6,
                "received_at_utc" to liveAt,
                "bpm" to 72
            )))
            CirqaDatabase(context).use { database ->
                assertEquals(1L, database.eventCount())
                assertEquals(0, database.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ).size)
            }

            allowFitCommit.countDown()
            assertEquals(FitImportQueue.State.COMPLETE, import.get(10, TimeUnit.SECONDS).state)
            CirqaDatabase(context).use { database ->
                assertEquals(1L, database.eventCount())
                assertEquals(setOf(saved.sha256), database.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ))
                assertEquals(1, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations", null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
            assertTrue("Verified original must remain available", File(originals, "${saved.sha256}.fit").isFile)
        } finally {
            allowFitCommit.countDown()
            worker.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test fun liveEventRetriesAfterBusyDuringActualFitWriteTransactionWithoutDuplication() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-live-write-transaction-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(root, "verified_fit")
        val queue = FitImportQueue(originals, File(root, "fit_import_queue"))
        val fit = syntheticHeartRateFit()
        val saved = queue.saveAndEnqueue(fit)
        val transactionStarted = CountDownLatch(1)
        val allowFitCommit = CountDownLatch(1)
        val liveAttemptBusy = CountDownLatch(1)
        val importWorker = Executors.newSingleThreadExecutor()
        val liveWorker = Executors.newSingleThreadExecutor()
        val liveQueue = BoundedLiveWriteQueue(executor = liveWorker, capacity = 1)
        try {
            val import = importWorker.submit<FitImportQueue.Job> {
                queue.process(saved.sha256) { original ->
                    CirqaDatabase(context).use { database ->
                        database.fitCommitAfterFirstWriteTestHook = { transactionDb ->
                            check(transactionDb.inTransaction()) { "FIT transaction must be active after its first SQL write" }
                            transactionStarted.countDown()
                            check(allowFitCommit.await(10, TimeUnit.SECONDS)) {
                                "Timed out waiting to release actual FIT write transaction"
                            }
                        }
                        checkNotNull(CirqaFitBackfill.importVerifiedFile(
                            original,
                            database,
                            "live-during-fit-transaction-test"
                        ))
                    }
                }
            }

            assertTrue("FIT must reach its actual SQLite write transaction",
                transactionStarted.await(10, TimeUnit.SECONDS))
            assertFalse("FIT transaction should remain open while live persistence competes", import.isDone)

            val liveLog = CirqaLocalLog(context).also {
                it.onSqliteBusyForTest = { liveAttemptBusy.countDown() }
            }
            val appendMetrics = AtomicReference<CirqaAppendMetrics>()
            liveLog.onAppendMetrics = { appendMetrics.set(it) }
            val liveFinished = CountDownLatch(1)
            val liveOutcome = AtomicReference<LiveWriteOutcome>()
            val submitted = liveQueue.submit {
                try {
                    val outcome = if (liveLog.append("reading", mapOf("service" to 6, "bpm" to 72))) {
                        LiveWriteOutcome.PERSISTED
                    } else {
                        LiveWriteOutcome.NOT_PERSISTED
                    }
                    liveOutcome.set(outcome)
                    outcome
                } finally {
                    liveFinished.countDown()
                }
            }
            assertTrue("first live write should be admitted", submitted.accepted)
            assertTrue("Live SQL must observe the real competing SQLite writer lock",
                liveAttemptBusy.await(10, TimeUnit.SECONDS))
            assertFalse("FIT transaction must still be held when live receives SQLITE_BUSY", import.isDone)
            val overloaded = liveQueue.submit { LiveWriteOutcome.PERSISTED }
            assertFalse("bounded live writer must reject while its only slot is active", overloaded.accepted)
            assertEquals(1L, overloaded.rejectedCount)

            allowFitCommit.countDown()
            assertTrue("live writer did not finish its bounded busy retry", liveFinished.await(10, TimeUnit.SECONDS))
            assertEquals(FitImportQueue.State.COMPLETE, import.get(10, TimeUnit.SECONDS).state)
            liveQueue.shutdown()
            assertTrue("queue executor did not drain", liveWorker.awaitTermination(10, TimeUnit.SECONDS))
            assertEquals(LiveWriteOutcome.PERSISTED, liveOutcome.get())
            assertTrue("real SQLite retry count is measured", appendMetrics.get().busyRetries >= 1)
            assertTrue("real SQLite retry wait is separated from append duration",
                appendMetrics.get().busyRetryWaitNs >= TimeUnit.MILLISECONDS.toNanos(200))
            assertTrue("time inside actual SQLite calls is recorded", appendMetrics.get().sqliteCallNs > 0L)
            assertTrue("append duration includes the actual lock contention",
                appendMetrics.get().elapsedNs >= appendMetrics.get().busyRetryWaitNs + appendMetrics.get().sqliteCallNs)
            assertEquals(1L, liveQueue.snapshot().persisted)
            assertEquals(1L, liveQueue.snapshot().rejected)
            assertEquals(0, liveQueue.snapshot().inFlight)

            CirqaDatabase(context).use { database ->
                assertEquals("live retry must insert exactly once", 1L, database.eventCount())
                assertEquals(1, database.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ).size)
                assertEquals(1, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations", null
                ).use { it.moveToFirst(); it.getInt(0) })
                assertEquals("ok", database.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }
            assertTrue("Verified FIT original must remain available", File(originals, "${saved.sha256}.fit").isFile)
        } finally {
            allowFitCommit.countDown()
            liveQueue.shutdown()
            importWorker.shutdown()
            if (!importWorker.awaitTermination(10, TimeUnit.SECONDS)) importWorker.shutdownNow()
            if (!liveWorker.awaitTermination(10, TimeUnit.SECONDS)) liveWorker.shutdownNow()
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
}

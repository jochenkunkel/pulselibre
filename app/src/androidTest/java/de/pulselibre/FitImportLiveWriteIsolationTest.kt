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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Proves live persistence is not held behind FIT decoding or work before the FIT write transaction. */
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

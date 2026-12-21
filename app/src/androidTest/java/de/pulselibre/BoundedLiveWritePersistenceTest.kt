package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BoundedLiveWritePersistenceTest {
    @Test
    fun burstPersistsEveryAcceptedWriteInOrderAndRejectsTheRest() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "bounded-live-write-").toFile()
        val context = isolatedContext(base, root)
        val executor = Executors.newFixedThreadPool(3)
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 4)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val acceptedSequences = mutableListOf<Int>()
        try {
            val first = queue.submit {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "timed out waiting to release first write" }
                persist(context, 0)
            }
            assertTrue(first.accepted)
            acceptedSequences += 0
            assertTrue(started.await(5, TimeUnit.SECONDS))

            var rejected = 0
            for (sequence in 1 until 40) {
                val result = queue.submit { persist(context, sequence) }
                if (result.accepted) acceptedSequences += sequence else rejected++
            }
            assertEquals(4, acceptedSequences.size)
            assertEquals(36, rejected)
            assertTrue(queue.snapshot().inFlight <= 4)

            release.countDown()
            queue.shutdown()
            assertTrue("accepted writes did not drain", executor.awaitTermination(15, TimeUnit.SECONDS))

            val snapshot = queue.snapshot()
            assertEquals(0, snapshot.inFlight)
            assertEquals(acceptedSequences.size.toLong(), snapshot.persisted)
            assertEquals(rejected.toLong(), snapshot.rejected)
            CirqaDatabase(context).use { database ->
                assertEquals(acceptedSequences.size.toLong(), database.eventCount())
                val storedSequences = database.readingLines().map { JSONObject(it).getInt("sequence") }
                assertEquals(acceptedSequences, storedSequences)
            }
        } finally {
            release.countDown()
            queue.shutdown()
            executor.awaitTermination(15, TimeUnit.SECONDS)
            root.deleteRecursively()
        }
    }

    @Test
    fun storageOpenFailureIsNotReportedAsPersisted() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val executor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = executor, capacity = 1)
        try {
            val result = queue.submit {
                val context = object : ContextWrapper(base) {
                    override fun getApplicationContext(): Context = this
                    override fun getDatabasePath(name: String): File = File(base.cacheDir, "fail-$name")
                    override fun openOrCreateDatabase(
                        name: String,
                        mode: Int,
                        factory: SQLiteDatabase.CursorFactory?,
                    ): SQLiteDatabase = throw SQLiteException("synthetic storage-open failure")
                    override fun openOrCreateDatabase(
                        name: String,
                        mode: Int,
                        factory: SQLiteDatabase.CursorFactory?,
                        errorHandler: android.database.DatabaseErrorHandler?,
                    ): SQLiteDatabase = throw SQLiteException("synthetic storage-open failure")
                }
                if (CirqaLocalLog(context).append("reading", mapOf("service" to 6))) {
                    LiveWriteOutcome.PERSISTED
                } else {
                    LiveWriteOutcome.NOT_PERSISTED
                }
            }
            assertTrue(result.accepted)
            queue.shutdown()
            assertTrue("failed write task did not finish", executor.awaitTermination(10, TimeUnit.SECONDS))

            val snapshot = queue.snapshot()
            assertEquals(1L, snapshot.finished)
            assertEquals(0L, snapshot.persisted)
            assertEquals(1L, snapshot.failed)
            assertEquals(0L, snapshot.rejected)
        } finally {
            queue.shutdown()
            executor.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    private fun persist(context: Context, sequence: Int): LiveWriteOutcome =
        if (CirqaLocalLog(context).append("reading", mapOf("service" to 6, "sequence" to sequence))) {
            LiveWriteOutcome.PERSISTED
        } else {
            LiveWriteOutcome.NOT_PERSISTED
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
            errorHandler: android.database.DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}

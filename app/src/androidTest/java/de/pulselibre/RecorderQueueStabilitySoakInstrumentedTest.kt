package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Synthetic-only API-35 recorder queue-boundary checks. A blocked writer deterministically fills all 64 slots at
 * 1/5/10/20 Hz and verifies the exact first explicit rejection, bounded drain, and no silent loss or duplicates.
 * All database and preferences live under an isolated per-test root; no hardware or real device data is used.
 */
@RunWith(AndroidJUnit4::class)
class RecorderQueueStabilitySoakInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        private val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
        private val preferenceNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val isolatedName = "${prefix}_$name"
            preferenceNames += isolatedName
            return base.getSharedPreferences(isolatedName, mode)
        }
        fun clearPreferences() {
            preferenceNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        }
    }

    @Test
    fun queueReachesCapacityAfter63SecondsAndExplicitlyRejectsTheNextOneHertzOffer() {
        runQueueCapacityBoundary(rateHz = 1)
    }

    @Test
    fun queueCapacityBoundaryAtFiveAndTenHertzMatchesCalculatedFillTime() {
        runQueueCapacityBoundary(rateHz = 5)
        runQueueCapacityBoundary(rateHz = 10)
    }

    @Test
    fun queueReachesCapacityAfter3Point15SecondsAndExplicitlyRejectsTheNext20HzOffer() {
        runQueueCapacityBoundary(rateHz = 20)
    }

    private fun runQueueCapacityBoundary(rateHz: Int) {
        require(rateHz in setOf(1, 5, 10, 20))
        val base = ApplicationProvider.getApplicationContext<Context>()
        val suffix = "${rateHz}hz-${System.nanoTime()}"
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "recorder-boundary-$suffix-").toFile()
        val context = IsolatedContext(base, root, "recorder-boundary-$suffix")
        val store = CirqaDatabaseEventLineStore(context)
        val log = CirqaLocalLog(store)
        val writer = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = writer, capacity = 64)
        val writerStarted = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val acceptedOutcomes = AtomicInteger()
        val failedOutcomes = AtomicInteger()
        val intervalMs = 1_000L / rateHz
        try {
            val initial = queue.submit(onComplete = { result ->
                if (result == LiveWriteTaskResult.PERSISTED) acceptedOutcomes.incrementAndGet()
                else failedOutcomes.incrementAndGet()
            }) {
                writerStarted.countDown()
                check(releaseWriter.await(75, TimeUnit.SECONDS)) { "boundary writer was not released" }
                queue.beginStoreCall()
                try {
                    if (log.append("reading", mapOf("service" to 6, "bpm" to 70, "sequence" to 0, "synthetic" to true)))
                        LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                } finally {
                    queue.endStoreCall()
                }
            }
            assertTrue(initial.accepted)
            assertTrue("first writer did not enter the controlled SQLite-call boundary",
                writerStarted.await(5, TimeUnit.SECONDS))
            val firstOfferAtMs = SystemClock.elapsedRealtime()

            // The blocked writer uses one slot; 63 queued arrivals fill the rest at 63/rate seconds.
            for (sequence in 1..63) {
                val target = firstOfferAtMs + sequence * intervalMs
                while (SystemClock.elapsedRealtime() < target) {
                    SystemClock.sleep((target - SystemClock.elapsedRealtime()).coerceAtMost(10L))
                }
                val result = queue.submit(onComplete = { outcome ->
                    if (outcome == LiveWriteTaskResult.PERSISTED) acceptedOutcomes.incrementAndGet()
                    else failedOutcomes.incrementAndGet()
                }) {
                    if (log.append("reading", mapOf(
                            "service" to 6, "bpm" to 70 + sequence % 20, "sequence" to sequence, "synthetic" to true,
                        ))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                }
                assertTrue("${rateHz}-Hz offer $sequence must be accepted before capacity is reached", result.accepted)
            }
            val full = queue.snapshot()
            assertEquals(64, full.inFlight)
            assertEquals(BoundedLiveWriteQueue.ProcessingPhase.WRITER, full.phase)
            assertEquals("a writer waiting before SQLite must not appear as an active store call", null, full.activeStoreCallMs)
            val expectedFullMs = 63L * intervalMs
            assertTrue("active writer age must reach the calculated $expectedFullMs-ms boundary",
                (full.activePhaseMs ?: 0L) >= expectedFullMs - 250L)
            assertTrue("oldest accepted task age must include the blocked writer",
                (full.oldestAgeMs ?: 0L) >= expectedFullMs - 250L)

            val nextOfferAtMs = firstOfferAtMs + 64L * intervalMs
            while (SystemClock.elapsedRealtime() < nextOfferAtMs) {
                SystemClock.sleep((nextOfferAtMs - SystemClock.elapsedRealtime()).coerceAtMost(10L))
            }
            val rejectedAt = SystemClock.elapsedRealtime()
            val rejected = queue.submit(onComplete = { failedOutcomes.incrementAndGet() }) {
                if (log.append("reading", mapOf("service" to 6, "bpm" to 71, "sequence" to 64, "synthetic" to true)))
                    LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
            }
            assertFalse("the 64th waiting offer must be explicitly rejected", rejected.accepted)
            assertEquals(64, rejected.inFlightAtRejection)
            assertEquals(64, rejected.capacityAtRejection)
            assertEquals(BoundedLiveWriteQueue.AdmissionRejection.QUEUE_FULL, rejected.admissionRejection)
            val blockedMs = rejectedAt - firstOfferAtMs
            val expectedRejectMs = 64L * intervalMs
            assertTrue("$rateHz-Hz first rejection should occur near ${expectedRejectMs}ms, got ${blockedMs}ms",
                blockedMs in expectedRejectMs..(expectedRejectMs + 2_000L))

            releaseWriter.countDown()
            queue.shutdown { drained.countDown() }
            assertTrue("accepted boundary tasks must drain", drained.await(30, TimeUnit.SECONDS))
            assertTrue(writer.awaitTermination(30, TimeUnit.SECONDS))
            store.close()

            assertEquals(64, acceptedOutcomes.get())
            assertEquals(0, failedOutcomes.get())
            assertEquals(64L, queue.snapshot().persisted)
            CirqaDatabase(context).use { db ->
                val lines = db.allLines()
                assertEquals("all accepted rows must exist independently of callbacks", 64, lines.size)
                val sequences = lines.map { JSONObject(it).getInt("sequence") }
                assertEquals(64, sequences.toSet().size)
                assertEquals((0..63).toList(), sequences.sorted())
                assertEquals("ok", db.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }
            println(
                "RECORDER_BOUNDARY rateHz=$rateHz capacity=64 expectedRejectMs=$expectedRejectMs " +
                    "blockedMs=$blockedMs accepted=64 rejected=1 " +
                    "persisted=64 failed=0 duplicates=0 peakQueue=${queue.snapshot().peakInFlight} " +
                    "phase=${full.phase} activeWriterMs=${full.activePhaseMs} activeStoreMs=${full.activeStoreCallMs} " +
                    "oldestAgeMs=${full.oldestAgeMs} " +
                    "scope=synthetic_blocked_writer",
            )
        } finally {
            releaseWriter.countDown()
            queue.shutdown()
            store.close()
            writer.shutdownNow()
            context.clearPreferences()
            root.deleteRecursively()
        }
    }
}

package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Synthetic emulator-only AP06.01/AP06.07 characterization. Two legacy/bounded pairs use ABBA order to reduce
 * simple order bias, but do not saturate the 128-entry bounded queue or measure rendered latency/energy.
 * PSS is sampled before/after (not peak). Values are observations, not pass thresholds or device evidence.
 */
@RunWith(AndroidJUnit4::class)
class RecorderWriteEfficiencyInstrumentedTest {
    private val base: Context = ApplicationProvider.getApplicationContext()

    private data class Result(
        val name: String,
        val wallMs: Long,
        val cpuMs: Long,
        val pssBeforeKb: Long,
        val pssAfterKb: Long,
        val persisted: Int,
        val sqliteCallMs: Long,
        val busyRetryWaitMs: Long,
        val queueWaitMs: Long,
        val maxQueueWaitMs: Long,
        val queueExecutionMs: Long?,
        val peakQueueDepth: Int,
        val rejected: Long,
    )

    @Test
    fun recordsComparableSyntheticWriteLatencyAndResourceObservations() {
        // Counterbalance the mode order across two pairs; do not infer a production gain from a single ordered run.
        val runs = listOf(
            measure("legacy-pair1", bounded = false),
            measure("bounded-pair1", bounded = true),
            measure("bounded-pair2", bounded = true),
            measure("legacy-pair2", bounded = false),
        )
        val legacy = runs.filter { it.name.startsWith("legacy-") }
        val bounded = runs.filter { it.name.startsWith("bounded-") }

        assertEquals(2, legacy.size)
        assertEquals(2, bounded.size)
        assertTrue("each legacy run must persist all synthetic writes", legacy.all { it.persisted == TASKS })
        assertTrue("each bounded run must persist all synthetic writes", bounded.all { it.persisted == TASKS })
        assertTrue("bounded runs must have no admission rejects", bounded.all { it.rejected == 0L })
        assertTrue("bounded depth must stay within admission capacity", bounded.all { it.peakQueueDepth <= CAPACITY })
        runs.forEach { Log.i("RecorderWriteBenchmark", "AP06_SYNTHETIC_RESULT sample=$it") }
    }

    private fun measure(name: String, bounded: Boolean): Result {
        val root = File(base.cacheDir, "recorder-efficiency-$name-${System.nanoTime()}")
        check(root.mkdirs())
        val context = isolatedContext(base, root)
        val log = CirqaLocalLog(context)
        check(log.append("benchmark_warmup", mapOf("synthetic" to true)))

        val executor = Executors.newSingleThreadExecutor()
        val queue = if (bounded) BoundedLiveWriteQueue(executor, CAPACITY) else null
        val remaining = CountDownLatch(TASKS)
        val persisted = java.util.concurrent.atomic.AtomicInteger(0)
        val sqliteCallNs = AtomicLong(0L)
        val busyRetryWaitNs = AtomicLong(0L)
        val unboundedQueueWaitNs = AtomicLong(0L)
        val unboundedMaxQueueWaitNs = AtomicLong(0L)
        val unboundedOutstanding = java.util.concurrent.atomic.AtomicInteger(0)
        val unboundedPeak = java.util.concurrent.atomic.AtomicInteger(0)
        log.onAppendMetrics = {
            sqliteCallNs.addAndGet(it.sqliteCallNs)
            busyRetryWaitNs.addAndGet(it.busyRetryWaitNs)
        }

        val pssBefore = Debug.getPss()
        val cpuBefore = Process.getElapsedCpuTime()
        val startedNs = SystemClock.elapsedRealtimeNanos()
        try {
            repeat(TASKS) { index ->
                val admittedNs = SystemClock.elapsedRealtimeNanos()
                if (queue != null) {
                    val submission = queue.submit(
                        onComplete = { remaining.countDown() },
                    ) {
                        if (log.append("benchmark_write", mapOf("synthetic" to true, "sequence" to index))) {
                            persisted.incrementAndGet()
                            LiveWriteOutcome.PERSISTED
                        } else {
                            LiveWriteOutcome.NOT_PERSISTED
                        }
                    }
                    assertTrue("bounded benchmark must admit within its declared capacity", submission.accepted)
                } else {
                    val outstanding = unboundedOutstanding.incrementAndGet()
                    unboundedPeak.accumulateAndGet(outstanding) { current, value -> maxOf(current, value) }
                    executor.execute {
                        val waitNs = (SystemClock.elapsedRealtimeNanos() - admittedNs).coerceAtLeast(0L)
                        unboundedQueueWaitNs.addAndGet(waitNs)
                        unboundedMaxQueueWaitNs.accumulateAndGet(waitNs) { current, value -> maxOf(current, value) }
                        try {
                            if (log.append("benchmark_write", mapOf("synthetic" to true, "sequence" to index))) {
                                persisted.incrementAndGet()
                            }
                        } finally {
                            unboundedOutstanding.decrementAndGet()
                            remaining.countDown()
                        }
                    }
                }
            }
            assertTrue("synthetic SQLite writes timed out", remaining.await(60, TimeUnit.SECONDS))
            queue?.shutdown()
            executor.shutdown()
            assertTrue("synthetic writer did not terminate", executor.awaitTermination(10, TimeUnit.SECONDS))
            val wallMs = TimeUnit.NANOSECONDS.toMillis(SystemClock.elapsedRealtimeNanos() - startedNs)
            val cpuMs = Process.getElapsedCpuTime() - cpuBefore
            val pssAfter = Debug.getPss()
            CirqaDatabase(context).use { assertEquals((TASKS + 1).toLong(), it.eventCount()) }
            val snapshot = queue?.snapshot()
            val result = Result(
                name = name,
                wallMs = wallMs,
                cpuMs = cpuMs,
                pssBeforeKb = pssBefore,
                pssAfterKb = pssAfter,
                persisted = persisted.get(),
                sqliteCallMs = TimeUnit.NANOSECONDS.toMillis(sqliteCallNs.get()),
                busyRetryWaitMs = TimeUnit.NANOSECONDS.toMillis(busyRetryWaitNs.get()),
                queueWaitMs = snapshot?.totalQueueWaitMs
                    ?: TimeUnit.NANOSECONDS.toMillis(unboundedQueueWaitNs.get()),
                maxQueueWaitMs = snapshot?.maxQueueWaitMs
                    ?: TimeUnit.NANOSECONDS.toMillis(unboundedMaxQueueWaitNs.get()),
                queueExecutionMs = snapshot?.totalExecutionMs,
                peakQueueDepth = snapshot?.peakInFlight ?: unboundedPeak.get(),
                rejected = snapshot?.rejected ?: 0L,
            )
            root.deleteRecursively()
            return result
        } finally {
            queue?.shutdown()
            executor.shutdownNow()
            root.deleteRecursively()
        }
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
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private companion object {
        const val TASKS = 100
        const val CAPACITY = 128
    }

    @Test
    fun batchingSyntheticComparisonOnIdenticalFixture() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val n = 200
        val lines = (0 until n).map { i ->
            val at = java.time.Instant.ofEpochMilli(1_790_000_000_000L + i * 1_000L)
            """{"schema":1,"type":"reading","received_at_utc":"$at","service":6,"bpm":${60 + i % 30}}"""
        }
        data class Variant(val name: String, val helperOpens: Int, val transactions: Int, val write: (Context) -> Unit)
        val variants = listOf(
            Variant("current-helper-per-write", helperOpens = n, transactions = n) { context ->
                lines.forEach { line -> CirqaDatabase(context).use { db -> check(db.insertLine(line)) } }
            },
            Variant("reused-helper-per-row-autocommit", helperOpens = 1, transactions = n) { context ->
                CirqaDatabase(context).use { db -> lines.forEach { check(db.insertLine(it)) } }
            },
            Variant("reused-helper-batch16-transaction", helperOpens = 1, transactions = (n + 15) / 16) { context ->
                CirqaDatabase(context).use { helper ->
                    val db = helper.writableDatabase
                    lines.chunked(16).forEach { batch ->
                        db.beginTransaction()
                        try {
                            batch.forEach { check(helper.insertLine(it)) }
                            db.setTransactionSuccessful()
                        } finally { db.endTransaction() }
                    }
                }
            },
            Variant("reused-helper-single-transaction", helperOpens = 1, transactions = 1) { context ->
                CirqaDatabase(context).use { helper ->
                    val db = helper.writableDatabase
                    db.beginTransaction()
                    try {
                        lines.forEach { check(helper.insertLine(it)) }
                        db.setTransactionSuccessful()
                    } finally { db.endTransaction() }
                }
            }
        )
        val samples = linkedMapOf<String, MutableList<Triple<Long, Long, Long>>>() // wall, cpu, bytes
        try {
            val orders = listOf(variants, variants.reversed())
            for (order in orders) {
                for (variant in order) {
                    val root = File(base.cacheDir, "batching-bench-${variant.name}-${System.nanoTime()}")
                    check(root.mkdirs())
                    val context = isolatedContext(base, root)
                    try {
                        val cpuBefore = Debug.threadCpuTimeNanos()
                        val wallStart = SystemClock.elapsedRealtimeNanos()
                        variant.write(context)
                        val wallNs = SystemClock.elapsedRealtimeNanos() - wallStart
                        val cpuNs = Debug.threadCpuTimeNanos() - cpuBefore
                        var bytes = 0L
                        CirqaDatabase(context).use { db ->
                            assertEquals(n.toLong(), db.eventCount())
                            assertEquals(lines, db.readingLines())
                            bytes = db.eventBytes()
                        }
                        samples.getOrPut(variant.name) { ArrayList() } += Triple(wallNs, cpuNs, bytes)
                    } finally {
                        root.deleteRecursively()
                    }
                }
            }
            val firstBytes = samples.values.first().first().third
            samples.values.forEach { list -> list.forEach { assertEquals(firstBytes, it.third) } }
            val msg = buildString {
                append("BATCHING_BENCH n=$n rounds=2 bytes=$firstBytes")
                for (variant in variants) {
                    val list = checkNotNull(samples[variant.name])
                    val avgWall = list.sumOf { it.first } / list.size
                    val avgCpu = list.sumOf { it.second } / list.size
                    append(" | ${variant.name}:wallMs=${"%.2f".format(java.util.Locale.ROOT, avgWall / 1_000_000.0)}")
                    append(",cpuMs=${"%.2f".format(java.util.Locale.ROOT, avgCpu / 1_000_000.0)}")
                    append(",helperOpens=${variant.helperOpens},transactions=${variant.transactions},inserts=$n")
                }
            }
            assertEquals("every variant must have both round samples", 2, samples.values.first().size)
            samples.values.forEach { assertEquals(2, it.size) }
            // Synthetic characterization only: no pass threshold and no production tuning/energy claim.
            Log.i("RecorderBatchingBenchmark", msg)
        } finally {
            // Directories are removed per sample; nothing global to clean.
        }
    }
}

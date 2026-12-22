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
}

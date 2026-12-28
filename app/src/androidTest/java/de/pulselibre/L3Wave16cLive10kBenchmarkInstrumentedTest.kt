package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.Process
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Independent Welle-16C supplement: 10,000 single-record live writes (old helper-per-call vs owner-helper).
 * Synthetic isolated SQLite only; no hardware, production data or energy claim.
 */
@RunWith(AndroidJUnit4::class)
class L3Wave16cLive10kBenchmarkInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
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
            val disk = "l3w16c-livebench-${root.name}-$name"
            names += disk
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

    private fun rec(index: Int) = CanonicalObservationRecord(
        deviceId = "l3w16c-live-bench",
        metric = "heart_rate",
        measuredAtEpochMillis = 1_800_000_000_000L + index * 1_000L,
        value = 60.0 + (index % 40),
        unit = "bpm",
        sampleId = "l3w16c-live-$index",
        receivedAtEpochMillis = 1_800_000_000_100L + index * 1_000L,
    )

    private fun usedHeap(): Long {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    private fun forceGc() {
        Runtime.getRuntime().gc(); Thread.sleep(60)
        Runtime.getRuntime().gc(); Thread.sleep(60)
    }

    private fun stat(name: String): Long? = try { Debug.getRuntimeStat(name)?.toLongOrNull() } catch (_: Throwable) { null }

    private fun percentile(sorted: List<Double>, fraction: Double): Double =
        if (sorted.isEmpty()) 0.0 else sorted[((sorted.size - 1) * fraction).toInt().coerceIn(0, sorted.lastIndex)]

    private data class Result(
        val opens: Int,
        val closes: Int,
        val totalMs: Double,
        val obsPerSec: Double,
        val p50Ms: Double,
        val p95Ms: Double,
        val p99Ms: Double,
        val maxMs: Double,
        val gateWaitTotalMs: Double,
        val gateWaitP95Ms: Double,
        val gateHoldTotalMs: Double,
        val gateHoldP95Ms: Double,
        val dbBytes: Long,
        val walBytes: Long,
        val peakWalBytes: Long,
        val retainedBytes: Long,
        val peakDeltaBytes: Long,
        val gcCount: Long,
        val gcMs: Long,
        val cpuMs: Long,
    )

    private fun execute(context: IsolatedContext, newLifecycle: Boolean, size: Int): Result {
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)
        val factory: (Context) -> CirqaDatabase = { ctx -> opens.incrementAndGet(); CirqaDatabase(ctx) }
        val closer: (CirqaDatabase) -> Unit = { db -> closes.incrementAndGet(); db.close() }
        val records = List(size) { rec(it) }
        val durations = ArrayList<Double>(size)
        val waits = ArrayList<Double>(size)
        val holds = ArrayList<Double>(size)
        forceGc()
        val baseline = usedHeap()
        val peak = AtomicLong(baseline)
        val sampling = AtomicBoolean(true)
        val sampler = Thread {
            while (sampling.get()) {
                peak.accumulateAndGet(usedHeap()) { a, b -> maxOf(a, b) }
                try { Thread.sleep(2) } catch (_: InterruptedException) { break }
            }
        }.also { it.start() }
        val gcBefore = stat("art.gc.gc-count") ?: 0L
        val gcTimeBefore = stat("art.gc.gc-time") ?: 0L
        val cpuBefore = Process.getElapsedCpuTime()
        val dbFile = context.getDatabasePath("cirqa_measurements.db")
        val walFile = File(dbFile.absolutePath + "-wal")
        var peakWal = 0L
        val persistStore = if (newLifecycle) DatabaseCanonicalObservationStore(context) else null
        val started = System.nanoTime()
        var result: Result? = null
        try {
            for ((index, record) in records.withIndex()) {
                val callStart = System.nanoTime()
                var gateAt = 0L
                val store = if (newLifecycle) persistStore!! else DatabaseCanonicalObservationStore(
                    context, helperCloser = closer, helperFactory = factory,
                )
                try {
                    val outcome = CirqaSqliteWriteGate.withWrite {
                        gateAt = System.nanoTime()
                        store.appendOne(record)
                    }
                    val callEnd = System.nanoTime()
                    assertTrue("live insert must be typed inserted: $outcome",
                        outcome is CanonicalObservationWriteOutcome.Inserted)
                    waits += (gateAt - callStart) / 1_000_000.0
                    holds += (callEnd - gateAt) / 1_000_000.0
                } finally {
                    if (!newLifecycle) store.close()
                }
                durations += (System.nanoTime() - callStart) / 1_000_000.0
                if (index % 100 == 0) {
                    val wal = if (walFile.isFile) walFile.length() else 0L
                    peakWal = maxOf(peakWal, wal)
                }
            }
        } finally {
            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
            if (newLifecycle) persistStore!!.close()
            sampling.set(false)
            sampler.join(2_000)
            val peakDelta = peak.get() - baseline
            val gcAfter = stat("art.gc.gc-count") ?: 0L
            val gcTimeAfter = stat("art.gc.gc-time") ?: 0L
            val cpuAfter = Process.getElapsedCpuTime()
            forceGc()
            val retained = usedHeap() - baseline
            val sorted = durations.sorted()
            val sortedWaits = waits.sorted()
            val sortedHolds = holds.sorted()
            val dbBytes = if (dbFile.isFile) dbFile.length() else 0L
            val walBytes = if (walFile.isFile) walFile.length() else 0L
            peakWal = maxOf(peakWal, walBytes)
            val openCount = if (newLifecycle) persistStore!!.helperOpenCount else opens.get()
            val closeCount = if (newLifecycle) persistStore!!.helperCloseCount else closes.get()
            result = Result(
                opens = openCount,
                closes = closeCount,
                totalMs = elapsedMs,
                obsPerSec = size * 1000.0 / elapsedMs.coerceAtLeast(0.001),
                p50Ms = percentile(sorted, 0.50),
                p95Ms = percentile(sorted, 0.95),
                p99Ms = percentile(sorted, 0.99),
                maxMs = sorted.lastOrNull() ?: 0.0,
                gateWaitTotalMs = waits.sum(),
                gateWaitP95Ms = percentile(sortedWaits, 0.95),
                gateHoldTotalMs = holds.sum(),
                gateHoldP95Ms = percentile(sortedHolds, 0.95),
                dbBytes = dbBytes,
                walBytes = walBytes,
                peakWalBytes = peakWal,
                retainedBytes = retained,
                peakDeltaBytes = peakDelta,
                gcCount = gcAfter - gcBefore,
                gcMs = gcTimeAfter - gcTimeBefore,
                cpuMs = cpuAfter - cpuBefore,
            )
        }
        return checkNotNull(result)
    }

    private fun log(mode: String, size: Int, r: Result) {
        val f = { v: Double -> "%.2f".format(Locale.ROOT, v) }
        val line =
            "L3_16C_LIVE10K mode=$mode size=$size opens=${r.opens} closes=${r.closes} " +
                "totalMs=${f(r.totalMs)} obsPerSec=${f(r.obsPerSec)} " +
                "p50Ms=${f(r.p50Ms)} p95Ms=${f(r.p95Ms)} p99Ms=${f(r.p99Ms)} maxMs=${f(r.maxMs)} " +
                "gateWaitTotalMs=${f(r.gateWaitTotalMs)} gateWaitP95Ms=${f(r.gateWaitP95Ms)} " +
                "gateHoldTotalMs=${f(r.gateHoldTotalMs)} gateHoldP95Ms=${f(r.gateHoldP95Ms)} " +
                "dbBytes=${r.dbBytes} walBytes=${r.walBytes} peakWalBytes=${r.peakWalBytes} " +
                "retainedBytes=${r.retainedBytes} peakDeltaBytes=${r.peakDeltaBytes} " +
                "gcCount=${r.gcCount} gcMs=${r.gcMs} cpuMs=${r.cpuMs} " +
                "scope=synthetic_sqlite_emulator_no_hardware_no_energy"
        Log.i("W16K_BENCH", line)
        println(line)
    }

    @Test fun compares10kSingleLiveWritesOldVsOwnerHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val size = 10_000
        val oldRoot = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-live-old-").toFile()
        val newRoot = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-live-new-").toFile()
        val oldContext = IsolatedContext(base, oldRoot)
        val newContext = IsolatedContext(base, newRoot)
        try {
            val oldResult = execute(oldContext, newLifecycle = false, size = size)
            val newResult = execute(newContext, newLifecycle = true, size = size)
            log("old_per_call", size, oldResult)
            log("new_owner", size, newResult)
            assertEquals(size, oldResult.opens)
            assertEquals(size, oldResult.closes)
            assertEquals(1, newResult.opens)
            assertEquals(1, newResult.closes)
            assertTrue("owner helper must be faster at 10k live writes",
                newResult.totalMs < oldResult.totalMs)
            assertEquals(size.toLong(), CirqaDatabase(newContext).use { helper ->
                helper.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations WHERE device_id = 'l3w16c-live-bench'", null
                ).use { it.moveToFirst(); it.getLong(0) }
            })
        } finally {
            oldContext.cleanup()
            newContext.cleanup()
        }
    }
}

package de.pulselibre

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Debug
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16B Quest 1: before/after benchmarks for one lazy lifecycle-owned canonical helper vs the previous
 * per-call helper open/close behaviour. Isolated synthetic observations only; no hardware, production data, battery or
 * energy claim.
 */
@RunWith(AndroidJUnit4::class)
class Wave16bCanonicalStoreBenchmarkInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val disk = "w16b-bench-${root.name}-$name"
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

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16b-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private fun rec(index: Int) = CanonicalObservationRecord(
        deviceId = "w16b-bench-device",
        metric = "heart_rate",
        measuredAtEpochMillis = 1_800_000_000_000L + index * 1_000L,
        value = 60.0 + (index % 40),
        unit = "bpm",
        sampleId = "w16b-bench-$index",
        receivedAtEpochMillis = 1_800_000_000_100L + index * 1_000L,
    )

    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    private fun forceGc() {
        Runtime.getRuntime().gc(); Thread.sleep(60)
        Runtime.getRuntime().gc(); Thread.sleep(60)
    }

    private fun runtimeStat(name: String): Long? =
        try { Debug.getRuntimeStat(name)?.toLongOrNull() } catch (_: Throwable) { null }

    private fun percentile(sorted: List<Double>, fraction: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val index = ((sorted.size - 1) * fraction).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }

    private fun fileSize(file: File): Long = if (file.isFile) file.length() else 0L

    private data class ScenarioResult(
        val samples: List<Double>,
        val gateHoldSamples: List<Double>,
        val gateHoldTotalMs: Double,
        val totalMs: Double,
        val obsPerSecond: Double,
        val opens: Int,
        val closes: Int,
        val dbBytes: Long,
        val walBytes: Long,
        val peakWalBytes: Long,
        val retainedBytes: Long,
        val peakDeltaBytes: Long,
        val gcCountDelta: Long,
        val gcTimeMsDelta: Long,
        val cpuMsDelta: Long,
        val pssKb: Long,
        val availMemMb: Long,
    )

    private fun executeAtomic(
        context: IsolatedContext,
        size: Int,
        newLifecycle: Boolean,
        chunk: Int = 100,
    ): ScenarioResult {
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)
        val closer: (CirqaDatabase) -> Unit = { db -> closes.incrementAndGet(); db.close() }
        val factory: (Context) -> CirqaDatabase = { ctx -> opens.incrementAndGet(); CirqaDatabase(ctx) }
        val records = List(size) { rec(it) }
        val durations = ArrayList<Double>(size / chunk)
        val gateHolds = ArrayList<Double>(size / chunk)
        forceGc()
        val baseline = usedHeap()
        val peak = AtomicLong(baseline)
        val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = Thread {
            while (sampling.get()) {
                peak.accumulateAndGet(usedHeap()) { a, b -> maxOf(a, b) }
                try { Thread.sleep(2) } catch (_: InterruptedException) { break }
            }
        }.also { it.start() }
        val gcBefore = runtimeStat("art.gc.gc-count") ?: 0L
        val gcTimeBefore = runtimeStat("art.gc.gc-time") ?: 0L
        val cpuBefore = Process.getElapsedCpuTime()
        val dbFile = context.getDatabasePath("cirqa_measurements.db")
        val walFile = File(dbFile.absolutePath + "-wal")
        var peakWal = 0L
        var dbBytes = 0L
        var walBytes = 0L
        val persisted = DatabaseCanonicalObservationStore(context)
        val started = System.nanoTime()
        var result: ScenarioResult? = null
        try {
            var index = 0
            while (index < size) {
                val end = minOf(index + chunk, size)
                val batch = records.subList(index, end)
                val callStart = System.nanoTime()
                if (newLifecycle) {
                    val report = CirqaSqliteWriteGate.withWrite {
                        val holdStart = System.nanoTime()
                        try {
                            persisted.appendAtomic(batch)
                        } finally {
                            gateHolds += (System.nanoTime() - holdStart) / 1_000_000.0
                        }
                    }
                    assertTrue("new lifecycle chunk must commit", report.committed)
                    assertEquals(batch.size, report.persistedCount)
                } else {
                    val store = DatabaseCanonicalObservationStore(context, helperCloser = closer, helperFactory = factory)
                    try {
                        val report = CirqaSqliteWriteGate.withWrite {
                            val holdStart = System.nanoTime()
                            try {
                                store.appendAtomic(batch)
                            } finally {
                                gateHolds += (System.nanoTime() - holdStart) / 1_000_000.0
                            }
                        }
                        assertTrue("old per-call helper chunk must commit", report.committed)
                        assertEquals(batch.size, report.persistedCount)
                    } finally {
                        store.close()
                    }
                }
                durations += (System.nanoTime() - callStart) / 1_000_000.0
                peakWal = maxOf(peakWal, fileSize(walFile))
                index = end
            }
            dbBytes = fileSize(dbFile)
            walBytes = fileSize(walFile)
            peakWal = maxOf(peakWal, walBytes)
        } finally {
            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
            if (newLifecycle) persisted.close()
            sampling.set(false)
            sampler.join(2_000)
            val peakDelta = peak.get() - baseline
            val gcAfter = runtimeStat("art.gc.gc-count") ?: 0L
            val gcTimeAfter = runtimeStat("art.gc.gc-time") ?: 0L
            val cpuAfter = Process.getElapsedCpuTime()
            forceGc()
            val retained = usedHeap() - baseline
            val sorted = durations.sorted()
            val pss = try { Debug.getPss() } catch (_: Throwable) { 0 }
            val am = context.getSystemService(ActivityManager::class.java)
            val mem = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mem)
            val openCount = if (newLifecycle) persisted.helperOpenCount else opens.get()
            val closeCount = if (newLifecycle) persisted.helperCloseCount else closes.get()
            result = ScenarioResult(
                samples = durations,
                gateHoldSamples = gateHolds,
                gateHoldTotalMs = gateHolds.sum(),
                totalMs = elapsedMs,
                obsPerSecond = size * 1000.0 / elapsedMs.coerceAtLeast(0.001),
                opens = openCount,
                closes = closeCount,
                dbBytes = dbBytes,
                walBytes = fileSize(dbFile),
                peakWalBytes = maxOf(peakWal, walBytes),
                retainedBytes = retained,
                peakDeltaBytes = peakDelta,
                gcCountDelta = gcAfter - gcBefore,
                gcTimeMsDelta = gcTimeAfter - gcTimeBefore,
                cpuMsDelta = cpuAfter - cpuBefore,
                pssKb = pss,
                availMemMb = mem.availMem / (1024L * 1024L),
            )
        }
        return checkNotNull(result)
    }

    private fun logAtomic(size: Int, mode: String, r: ScenarioResult) {
        val sorted = r.samples.sorted()
        val gateSorted = r.gateHoldSamples.sorted()
        val fmt = { v: Double -> "%.2f".format(Locale.ROOT, v) }
        println(
            "W16B_HELPER_BENCH kind=atomic mode=$mode size=$size chunk=100 samples=${r.samples.size} " +
                "opens=${r.opens} closes=${r.closes} totalMs=${fmt(r.totalMs)} obsPerSec=${fmt(r.obsPerSecond)} " +
                "p50Ms=${fmt(percentile(sorted, 0.50))} p95Ms=${fmt(percentile(sorted, 0.95))} " +
                "p99Ms=${fmt(percentile(sorted, 0.99))} maxMs=${fmt(sorted.lastOrNull() ?: 0.0)} " +
                "writeGateHoldTotalMs=${fmt(r.gateHoldTotalMs)} " +
                "writeGateHoldMs[p50,p95,p99,max]=[" +
                "${fmt(percentile(gateSorted, 0.50))},${fmt(percentile(gateSorted, 0.95))}," +
                "${fmt(percentile(gateSorted, 0.99))},${fmt(gateSorted.lastOrNull() ?: 0.0)}] " +
                "dbBytes=${r.dbBytes} walBytes=${r.walBytes} peakWalBytes=${r.peakWalBytes} " +
                "retainedBytes=${r.retainedBytes} peakDeltaBytes=${r.peakDeltaBytes} " +
                "gcCount=${r.gcCountDelta} gcMs=${r.gcTimeMsDelta} cpuMs=${r.cpuMsDelta} " +
                "pssKb=${r.pssKb} availMemMb=${r.availMemMb} api=${Build.VERSION.SDK_INT} " +
                "scope=synthetic_sqlite_emulator_no_hardware_no_energy"
        )
    }

    private fun executeLive1k(context: IsolatedContext, newLifecycle: Boolean): ScenarioResult {
        val opens = AtomicInteger(0)
        val closes = AtomicInteger(0)
        val closer: (CirqaDatabase) -> Unit = { db -> closes.incrementAndGet(); db.close() }
        val factory: (Context) -> CirqaDatabase = { ctx -> opens.incrementAndGet(); CirqaDatabase(ctx) }
        val size = 1_000
        val records = List(size) { rec(it) }
        val durations = ArrayList<Double>(size)
        val gateHolds = ArrayList<Double>(size)
        forceGc()
        val baseline = usedHeap()
        val peak = AtomicLong(baseline)
        val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = Thread {
            while (sampling.get()) {
                peak.accumulateAndGet(usedHeap()) { a, b -> maxOf(a, b) }
                try { Thread.sleep(2) } catch (_: InterruptedException) { break }
            }
        }.also { it.start() }
        val gcBefore = runtimeStat("art.gc.gc-count") ?: 0L
        val gcTimeBefore = runtimeStat("art.gc.gc-time") ?: 0L
        val cpuBefore = Process.getElapsedCpuTime()
        val dbFile = context.getDatabasePath("cirqa_measurements.db")
        val walFile = File(dbFile.absolutePath + "-wal")
        var peakWal = 0L
        var dbBytes = 0L
        var walBytes = 0L
        val persisted = DatabaseCanonicalObservationStore(context)
        val started = System.nanoTime()
        var result: ScenarioResult? = null
        try {
            for (record in records) {
                val callStart = System.nanoTime()
                if (newLifecycle) {
                    val outcome = CirqaSqliteWriteGate.withWrite {
                        val holdStart = System.nanoTime()
                        try {
                            persisted.appendOne(record)
                        } finally {
                            gateHolds += (System.nanoTime() - holdStart) / 1_000_000.0
                        }
                    }
                    assertTrue("live insert must be typed inserted: $outcome",
                        outcome is CanonicalObservationWriteOutcome.Inserted)
                } else {
                    val store = DatabaseCanonicalObservationStore(context, helperCloser = closer, helperFactory = factory)
                    try {
                        val outcome = CirqaSqliteWriteGate.withWrite {
                            val holdStart = System.nanoTime()
                            try {
                                store.appendOne(record)
                            } finally {
                                gateHolds += (System.nanoTime() - holdStart) / 1_000_000.0
                            }
                        }
                        assertTrue("old live insert must be inserted: $outcome",
                            outcome is CanonicalObservationWriteOutcome.Inserted)
                    } finally {
                        store.close()
                    }
                }
                durations += (System.nanoTime() - callStart) / 1_000_000.0
                peakWal = maxOf(peakWal, fileSize(walFile))
            }
            dbBytes = fileSize(dbFile)
            walBytes = fileSize(walFile)
            peakWal = maxOf(peakWal, walBytes)
        } finally {
            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
            if (newLifecycle) persisted.close()
            sampling.set(false)
            sampler.join(2_000)
            val peakDelta = peak.get() - baseline
            val gcAfter = runtimeStat("art.gc.gc-count") ?: 0L
            val gcTimeAfter = runtimeStat("art.gc.gc-time") ?: 0L
            val cpuAfter = Process.getElapsedCpuTime()
            forceGc()
            val retained = usedHeap() - baseline
            val sorted = durations.sorted()
            val pss = try { Debug.getPss() } catch (_: Throwable) { 0 }
            val am = context.getSystemService(ActivityManager::class.java)
            val mem = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mem)
            val openCount = if (newLifecycle) persisted.helperOpenCount else opens.get()
            val closeCount = if (newLifecycle) persisted.helperCloseCount else closes.get()
            result = ScenarioResult(
                samples = durations,
                gateHoldSamples = gateHolds,
                gateHoldTotalMs = gateHolds.sum(),
                totalMs = elapsedMs,
                obsPerSecond = size * 1000.0 / elapsedMs.coerceAtLeast(0.001),
                opens = openCount,
                closes = closeCount,
                dbBytes = dbBytes,
                walBytes = fileSize(dbFile),
                peakWalBytes = maxOf(peakWal, walBytes),
                retainedBytes = retained,
                peakDeltaBytes = peakDelta,
                gcCountDelta = gcAfter - gcBefore,
                gcTimeMsDelta = gcTimeAfter - gcTimeBefore,
                cpuMsDelta = cpuAfter - cpuBefore,
                pssKb = pss,
                availMemMb = mem.availMem / (1024L * 1024L),
            )
            logAtomic(size, "live1k_${if (newLifecycle) "new_owner" else "old_per_call"}", checkNotNull(result))
        }
        return checkNotNull(result)
    }

    @Test fun comparesHelperOpenThroughputLatencyHeapGcCpuWalAndDiagnosticsCost() {
        for (size in listOf(1_000, 10_000, 50_000)) {
            val oldContext = isolated("old-$size")
            val newContext = isolated("new-$size")
            try {
                logAtomic(size, "old_per_call", executeAtomic(oldContext, size, newLifecycle = false))
                logAtomic(size, "new_owner", executeAtomic(newContext, size, newLifecycle = true))
            } finally {
                oldContext.cleanup(); newContext.cleanup()
            }
        }
        val liveOld = isolated("live-old")
        val liveNew = isolated("live-new")
        try {
            executeLive1k(liveOld, newLifecycle = false)
            executeLive1k(liveNew, newLifecycle = true)
        } finally {
            liveOld.cleanup(); liveNew.cleanup()
        }

        // Diagnostics cost after Welle 16A: 10k in-memory records + explicit flush, no synchronous commit per event.
        val diagContext = isolated("diag")
        try {
            WearableCanonicalDiagnostics.clear(diagContext)
            val outcome = CanonicalObservationWriteOutcome.Inserted(rec(1))
            val count = 10_000
            val recordedStart = System.nanoTime()
            repeat(count) { WearableCanonicalDiagnostics.recordLiveOutcome(diagContext, outcome) }
            val recordedNs = System.nanoTime() - recordedStart
            val flushStart = System.nanoTime()
            assertTrue(WearableCanonicalDiagnostics.flush(diagContext))
            val flushNs = System.nanoTime() - flushStart
            val snapshot = WearableCanonicalDiagnostics.read(diagContext)
            assertEquals(count, snapshot.counts["live_inserted"])
            println(
                "W16B_HELPER_BENCH kind=diagnostics events=$count recordMs=${"%.3f".format(Locale.ROOT, recordedNs / 1_000_000.0)} " +
                    "recordPerEventUs=${"%.3f".format(Locale.ROOT, recordedNs / 1000.0 / count)} " +
                    "flushMs=${"%.3f".format(Locale.ROOT, flushNs / 1_000_000.0)} " +
                    "prefsCommitCoalesced=single_flush " +
                    "scope=synthetic_in_memory_diagnostics_no_hardware_no_energy"
            )
            WearableCanonicalDiagnostics.clear(diagContext)
        } finally {
            diagContext.cleanup()
        }
    }
}

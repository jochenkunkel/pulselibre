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
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * R1 synthetic isolated-database characterization: legacy helper-per-append vs service-owned lazy helper reuse.
 * Every event remains a separate autocommit `insertLine`; this measures software write-path cost and WAL/db sizes on
 * the emulator only. It is not physical-device, BLE, energy, or rendered-latency evidence.
 */
@RunWith(AndroidJUnit4::class)
class RecorderHelperReuseBenchmarkInstrumentedTest {
    private val base: Context = ApplicationProvider.getApplicationContext()

    private data class Result(
        val mode: String,
        val profile: String,
        val requested: Int,
        val persisted: Int,
        val wallMs: Long,
        val cpuMs: Long,
        val sqliteCallMs: Long,
        val helperOpens: Int?,
        val helperCloses: Int?,
        val dbBytes: Long,
        val walBytes: Long,
        val pssBeforeKb: Long,
        val pssAfterKb: Long,
    )

    private fun isolatedContext(root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = root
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

    private fun newRoot(tag: String): File =
        Files.createTempDirectory(base.cacheDir.toPath(), "recorder-r1-$tag-").toFile()

    private fun appendBurst(
        log: CirqaLocalLog,
        requested: Int,
        label: String,
    ): Triple<Int, Long, Long> {
        val persisted = AtomicInteger(0)
        var sqliteNs = 0L
        log.onAppendMetrics = { sqliteNs += it.sqliteCallNs }
        val startedNs = SystemClock.elapsedRealtimeNanos()
        for (index in 0 until requested) {
            val lineKind = if (index % 5 == 0) "session_event" else "reading"
            val fields = if (lineKind == "reading") {
                mapOf("service" to 6, "bpm" to 60 + (index % 40), "sequence" to index, "synthetic" to true)
            } else {
                mapOf("sequence" to index, "mode" to label, "synthetic" to true)
            }
            if (log.append(lineKind, fields)) persisted.incrementAndGet()
        }
        val wallNs = SystemClock.elapsedRealtimeNanos() - startedNs
        return Triple(persisted.get(), wallNs, sqliteNs)
    }

    private fun measure(
        mode: String,
        profile: String,
        requested: Int,
        root: File,
    ): Result {
        val context = isolatedContext(root)
        val store = if (mode == "legacy") null else CirqaDatabaseEventLineStore(context)
        val log = if (store == null) CirqaLocalLog(context) else CirqaLocalLog(store)
        val pssBefore = Debug.getPss()
        val cpuBefore = Process.getElapsedCpuTime()
        try {
            val (persisted, wallNs, sqliteNs) = appendBurst(log, requested, profile)
            val db = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            val wal = File(db.parentFile, "${db.name}-wal")
            val dbBytes = db.length()
            val walBytes = wal.length()
            store?.close()
            val cpuMs = Process.getElapsedCpuTime() - cpuBefore
            val pssAfter = Debug.getPss()
            CirqaDatabase(context).use { database ->
                assertEquals("all accepted synthetic events must be committed ($mode $profile)", requested.toLong(), database.eventCount())
                assertEquals("all synthetic lines must be unique", requested, database.allLines().toSet().size)
            }
            val result = Result(
                mode = mode,
                profile = profile,
                requested = requested,
                persisted = persisted,
                wallMs = TimeUnit.NANOSECONDS.toMillis(wallNs),
                cpuMs = cpuMs,
                sqliteCallMs = TimeUnit.NANOSECONDS.toMillis(sqliteNs),
                helperOpens = store?.openCount,
                helperCloses = store?.closeCount,
                dbBytes = dbBytes,
                walBytes = walBytes,
                pssBeforeKb = pssBefore,
                pssAfterKb = pssAfter,
            )
            if (store != null) {
                assertEquals("R1 must open exactly one helper per run", 1, store.openCount)
                assertEquals("R1 must close the helper exactly once", 1, store.closeCount)
            }
            return result
        } finally {
            store?.close()
        }
    }

    @Test
    fun legacyVersusHelperReuseAcrossLongerProfilesWithCounterbalancedOrder() {
        // Warm up SQLite and page cache without contributing samples.
        val warmRoot = newRoot("warmup")
        try {
            measure("reuse", "warmup", 20, warmRoot)
        } finally {
            warmRoot.deleteRecursively()
        }

        val profiles = listOf(
            Triple(200, 4, "200"),
            Triple(1_000, 2, "1000"),
            Triple(10_000, 1, "10000"),
        )
        for ((size, pairs, label) in profiles) {
            for (pair in 0 until pairs) {
                val first = if (pair % 2 == 0) "legacy" else "reuse"
                val second = if (first == "legacy") "reuse" else "legacy"
                for (mode in listOf(first, second)) {
                    val root = newRoot("$label-$mode-$pair")
                    try {
                        val result = measure(mode, label, size, root)
                        Log.i(TAG, "R1_BENCHMARK $result")
                        assertTrue("$mode $label persisted count mismatch", result.persisted == size)
                    } finally {
                        root.deleteRecursively()
                    }
                }
            }
        }
    }

    @Test
    fun mixedLoadWithParallelReadersTracksWalWithoutLostOrDuplicateEvents() {
        val root = newRoot("mixed")
        val context = isolatedContext(root)
        // Initialize schema/WAL before concurrent readers, matching an app whose database already exists.
        CirqaDatabase(context).use { assertTrue(it.eventCount() == 0L) }
        val store = CirqaDatabaseEventLineStore(context)
        val log = CirqaLocalLog(store)
        val stopReaders = AtomicBoolean(false)
        val readerCount = AtomicInteger(0)
        val readerErrors = AtomicInteger(0)
        val readerErrorKinds = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        val maxWalBytes = AtomicInteger(0)
        val readers = Executors.newFixedThreadPool(2)
        val writer = Executors.newSingleThreadExecutor()
        fun recordReaderError(error: Throwable) {
            readerErrors.incrementAndGet()
            readerErrorKinds.computeIfAbsent(error.javaClass.simpleName) { AtomicInteger(0) }.incrementAndGet()
        }
        try {
            val readersDone = readers.submit {
                while (!stopReaders.get()) {
                    try {
                        CirqaDatabase(context).use { db ->
                            assertTrue(db.eventCount() >= 0)
                            val bytes = File(context.getDatabasePath(CirqaDatabase.DATABASE_NAME).parentFile,
                                "${CirqaDatabase.DATABASE_NAME}-wal").length()
                            maxWalBytes.accumulateAndGet(bytes.toInt()) { a, b -> maxOf(a, b) }
                        }
                        readerCount.incrementAndGet()
                    } catch (error: Throwable) {
                        recordReaderError(error)
                    }
                }
            }
            val readsDone = readers.submit {
                while (!stopReaders.get()) {
                    try {
                        CirqaDatabase(context).use { it.eventCount() }
                        readerCount.incrementAndGet()
                    } catch (error: Throwable) {
                        recordReaderError(error)
                    }
                }
            }
            val persisted = AtomicInteger(0)
            val writerFuture = writer.submit {
                // Alternating bursts and pauses approximate changing load while readers stay active.
                var sequence = 0
                repeat(20) { batch ->
                    repeat(100) {
                        val ok = log.append(
                            if (sequence % 5 == 0) "session_event" else "reading",
                            mapOf("service" to 6, "bpm" to 60 + (sequence % 40), "sequence" to sequence, "batch" to batch),
                        )
                        if (ok) persisted.incrementAndGet()
                        sequence++
                    }
                    if (batch % 4 == 0) Thread.sleep(15)
                }
            }
            writerFuture.get(30, TimeUnit.SECONDS)
            stopReaders.set(true)
            readersDone.get(10, TimeUnit.SECONDS)
            readsDone.get(10, TimeUnit.SECONDS)

            val db = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            val wal = File(db.parentFile, "${db.name}-wal")
            val beforeClose = Debug.getPss()
            assertEquals("reader failures must be zero", 0, readerErrors.get())
            assertTrue("readers must observe the live database", readerCount.get() > 0)
            assertEquals(2_000, persisted.get())
            assertEquals(1, store.openCount)
            Log.i(
                TAG,
                "R1_MIXED persisted=${persisted.get()} readerReads=${readerCount.get()} readerErrors=${readerErrors.get()} " +
                    "readerErrorKinds=${readerErrorKinds.mapValues { it.value.get() }} " +
                    "helperOpens=${store.openCount} dbBytes=${db.length()} walBytes=${wal.length()} " +
                    "maxObservedWalBytes=${maxWalBytes.get()} pssKb=$beforeClose scope=isolated_synthetic_parallel_readers",
            )
            store.close()
            assertEquals(1, store.closeCount)
            CirqaDatabase(context).use { dbHandle ->
                assertEquals(2_000L, dbHandle.eventCount())
                assertEquals(2_000, dbHandle.allLines().toSet().size)
            }
            Log.i(TAG, "R1_MIXED_AFTER_CLOSE dbBytes=${db.length()} walBytes=${wal.length()} helperCloses=${store.closeCount}")
        } finally {
            stopReaders.set(true)
            readers.shutdownNow()
            writer.shutdownNow()
            store.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun repeatedStartStopCyclesReopenFreshHelpersAndPreserveCommittedEvents() {
        val root = newRoot("cycles")
        val context = isolatedContext(root)
        var expected = 0
        try {
            for (cycle in 0 until 20) {
                val store = CirqaDatabaseEventLineStore(context)
                val log = CirqaLocalLog(store)
                val (persisted, _, _) = appendBurst(log, 100, "cycle-$cycle")
                assertEquals(100, persisted)
                assertEquals(1, store.openCount)
                assertEquals(0, store.closeCount)
                store.close()
                assertEquals(1, store.closeCount)
                expected += 100
                CirqaDatabase(context).use { assertEquals(expected.toLong(), it.eventCount()) }
            }
            logSize(root, "R1_CYCLES_AFTER_CLOSE")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun continuousLoadObservesWalGrowthAutoCheckpointAndPreservesAllEvents() {
        val root = newRoot("wal")
        val context = isolatedContext(root)
        CirqaDatabase(context).use { assertTrue(it.eventCount() == 0L) }
        val store = CirqaDatabaseEventLineStore(context)
        val log = CirqaLocalLog(store)
        val db = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
        val wal = File(db.parentFile, "${db.name}-wal")
        var persisted = 0
        var maxWal = 0L
        val checkpoints = ArrayList<String>()
        try {
            val cpuBefore = Process.getElapsedCpuTime()
            val wallBefore = SystemClock.elapsedRealtimeNanos()
            repeat(20) { batch ->
                for (i in 0 until 1_000) {
                    val sequence = batch * 1_000 + i
                    val ok = log.append(
                        if (sequence % 7 == 0) "session_event" else "reading",
                        mapOf("service" to 6, "bpm" to 60 + (sequence % 40), "sequence" to sequence, "batch" to batch),
                    )
                    if (ok) persisted++
                }
                val currentWal = wal.length()
                if (currentWal > maxWal) maxWal = currentWal
                if (batch % 4 == 0 || currentWal < maxWal) {
                    checkpoints += "batch=${batch + 1} dbBytes=${db.length()} walBytes=$currentWal"
                }
            }
            val wallMs = TimeUnit.NANOSECONDS.toMillis(SystemClock.elapsedRealtimeNanos() - wallBefore)
            val cpuMs = Process.getElapsedCpuTime() - cpuBefore
            Log.i(
                TAG,
                "R1_WAL persisted=$persisted wallMs=$wallMs cpuMs=$cpuMs helperOpens=${store.openCount} " +
                    "maxWalBytes=$maxWal dbBytes=${db.length()} walBeforeClose=${wal.length()} " +
                    "samples=${checkpoints.joinToString(";")}",
            )
            assertEquals(20_000, persisted)
            assertEquals(1, store.openCount)
            assertEquals(0, store.closeCount)
            store.close()
            assertEquals(1, store.closeCount)
            Log.i(TAG, "R1_WAL_AFTER_CLOSE dbBytes=${db.length()} walBytes=${wal.length()}")
            CirqaDatabase(context).use { database ->
                assertEquals(20_000L, database.eventCount())
                assertEquals(20_000, database.allLines().toSet().size)
            }
        } finally {
            store.close()
            root.deleteRecursively()
        }
    }

    private fun logSize(root: File, tag: String) {
        val db = File(root, CirqaDatabase.DATABASE_NAME)
        val wal = File(root, "${db.name}-wal")
        val shm = File(root, "${db.name}-shm")
        Log.i(tag, "R1_SIZE dbBytes=${db.length()} walBytes=${wal.length()} shmBytes=${shm.length()}")
    }

    private companion object {
        const val TAG = "RecorderR1Benchmark"
    }
}

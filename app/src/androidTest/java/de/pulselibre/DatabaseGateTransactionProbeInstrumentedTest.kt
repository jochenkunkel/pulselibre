package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Agent 2 #1194 independent probe: separate the write-gate hold from the actual SQLite transaction duration
 * for a realistic bulk transaction while a live append waits. Synthetic isolated database only.
 */
@RunWith(AndroidJUnit4::class)
class DatabaseGateTransactionProbeInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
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
            val disk = "${prefix}_$name"
            names += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "gate-tx-probe-").toFile()
        return IsolatedContext(base, root, "gate-tx-probe-${UUID.randomUUID()}-")
    }

    private fun SQLiteDatabase.count(sql: String): Long =
        rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }

    private fun fileBytes(context: Context, name: String): String {
        val main = context.getDatabasePath(name)
        val wal = File(main.path + "-wal")
        return "${main.length()}/${wal.length()}"
    }

    private fun directoryBytes(root: File): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun SQLiteDatabase.assertQuickCheckOk() {
        val result = rawQuery("PRAGMA quick_check", null).use { c -> if (c.moveToFirst()) c.getString(0) else null }
        assertEquals("ok", result)
    }

    private fun median(values: List<Double>): Double = values.sorted()[values.size / 2]

    @Test
    fun bulkTransactionDurationIsSeparatedFromWriteGateHoldAndWaitingLiveAppend() {
        val rounds = 3
        val bulkRows = 20_000
        val txDurations = ArrayList<Double>()
        val gateHolds = ArrayList<Double>()
        val appendWaits = ArrayList<Double>()
        val appendWrites = ArrayList<Double>()
        val gateWaits = ArrayList<Double>()
        val postReleases = ArrayList<Double>()
        val appendEndToEnd = ArrayList<Double>()
        try {
            repeat(rounds) { round ->
                val context = isolated()
                val executor = Executors.newSingleThreadExecutor()
                val liveStore = CirqaDatabaseEventLineStore(context)
                val liveLog = CirqaLocalLog(liveStore)
                val queue = BoundedLiveWriteQueue(executor = executor, capacity = 64)
                val busyRetries = java.util.concurrent.atomic.AtomicInteger()
                val busyWaitMs = AtomicLong()
                liveLog.onAppendMetrics = { m ->
                    queue.recordStoreMetrics(m.sqliteCallNs, m.busyRetryWaitNs, m.busyRetries)
                    busyRetries.addAndGet(m.busyRetries)
                    busyWaitMs.addAndGet(m.busyRetryWaitNs / 1_000_000L)
                }
                val gateAcquired = AtomicLong()
                val txStart = AtomicLong()
                val txEnd = AtomicLong()
                val gateReleased = AtomicLong()
                val txInProgress = CountDownLatch(1)
                val holderFailure = AtomicReference<Throwable?>()
                try {
                    val db = CirqaDatabase(context)
                    db.ensureHistoricalStoreCopied()
                    val pssBefore = try { Debug.getPss() } catch (_: Exception) { -1 }
                    val dirBefore = directoryBytes(context.root)
                    val holder = Thread {
                        try {
                            val w = db.writableDatabase
                            CirqaSqliteWriteGate.withWrite {
                                gateAcquired.set(System.nanoTime())
                                w.beginTransaction()
                                try {
                                    txStart.set(System.nanoTime())
                                    val insert = w.compileStatement(
                                        """INSERT INTO events(line_sha256,received_at_utc,dashboard_time,kind,service,payload_json)
                                           VALUES(?,?,?,?,?,?)"""
                                    )
                                    for (i in 0 until bulkRows) {
                                        insert.clearBindings()
                                        insert.bindString(1, "%064x".format(round * bulkRows + i + 1))
                                        insert.bindString(2, "2027-01-01T00:00:00Z")
                                        insert.bindString(3, "2027-01-01T00:00")
                                        insert.bindString(4, "diagnostic")
                                        insert.bindNull(5)
                                        insert.bindString(6, "{}")
                                        insert.executeInsert()
                                        if (i == 500) txInProgress.countDown()
                                    }
                                    w.setTransactionSuccessful()
                                } finally {
                                    w.endTransaction()
                                    txEnd.set(System.nanoTime())
                                }
                                gateReleased.set(System.nanoTime())
                            }
                            db.close()
                        } catch (t: Throwable) {
                            holderFailure.set(t)
                        }
                    }.apply { start() }
                    assertTrue("bulk transaction must enter progress", txInProgress.await(10, TimeUnit.SECONDS))
                    val waitNs = ConcurrentLinkedQueue<Long>()
                    val writeNs = ConcurrentLinkedQueue<Long>()
                    val endToEndNs = ConcurrentLinkedQueue<Long>()
                    val taskStartedNs = AtomicLong()
                    val appendDoneNs = AtomicLong()
                    val submitted = System.nanoTime()
                    val done = CountDownLatch(1)
                    val accepted = queue.submit(
                        onComplete = { completion ->
                            endToEndNs += System.nanoTime() - submitted
                            assertTrue("live write must persist", completion == LiveWriteTaskResult.PERSISTED)
                            done.countDown()
                        }
                    ) {
                        val started = System.nanoTime()
                        taskStartedNs.set(started)
                        waitNs += started - submitted
                        val ok = liveLog.append("reading", mapOf("service" to 6, "bpm" to 71, "synthetic" to true))
                        appendDoneNs.set(System.nanoTime())
                        writeNs += appendDoneNs.get() - started
                        if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                    }
                    assertTrue("live offer must be accepted", accepted.accepted)
                    holder.join(20_000)
                    assertFalse("bulk holder must finish", holder.isAlive)
                    assertTrue("holder failure: ${holderFailure.get()}", holderFailure.get() == null)
                    queue.shutdown { }
                    assertTrue("live append must complete", done.await(15, TimeUnit.SECONDS))
                    executor.shutdown()
                    assertTrue("live executor must terminate", executor.awaitTermination(10, TimeUnit.SECONDS))
                    val txNs = txEnd.get() - txStart.get()
                    val gateNs = gateReleased.get() - gateAcquired.get()
                    val beforeTxNs = txStart.get() - gateAcquired.get()
                    assertTrue("transaction must be measurable", txNs > 0L)
                    assertTrue("transaction must be inside gate hold", gateNs >= txNs)
                    assertTrue("gate hold before transaction must be non-negative", beforeTxNs >= 0L)
                    val waitSample = waitNs.single() / 1_000_000.0
                    val writeSample = writeNs.single() / 1_000_000.0
                    val endSample = endToEndNs.single() / 1_000_000.0
                    val gateWaitSample = (gateReleased.get() - taskStartedNs.get()).coerceAtLeast(0L) / 1_000_000.0
                    val postReleaseSample = (appendDoneNs.get() - gateReleased.get()).coerceAtLeast(0L) / 1_000_000.0
                    assertTrue("live append must wait for the bulk gate holder (gateWait=${gateWaitSample}ms)", gateWaitSample >= 1.0)
                    CirqaDatabase(context).use { check ->
                        val r = check.readableDatabase
                        r.assertQuickCheckOk()
                        assertEquals("bulk rows persisted once", bulkRows.toLong(),
                            r.count("SELECT COUNT(*) FROM events WHERE kind='diagnostic'"))
                        assertEquals("waiting live row persisted exactly once", 1L,
                            r.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                    }
                    val pssAfter = try { Debug.getPss() } catch (_: Exception) { -1 }
                    val txMs = txNs / 1_000_000.0
                    val gateMs = gateNs / 1_000_000.0
                    txDurations += txMs
                    gateHolds += gateMs
                    appendWaits += waitSample
                    appendWrites += writeSample
                    appendEndToEnd += endSample
                    gateWaits += gateWaitSample
                    postReleases += postReleaseSample
                    println(
                        "DB_GATE_TX_PROBE round=${round + 1} bulkRows=$bulkRows " +
                            "gateHoldMs=${"%.3f".format(java.util.Locale.ROOT, gateMs)} " +
                            "holdBeforeTxMs=${"%.3f".format(java.util.Locale.ROOT, beforeTxNs / 1_000_000.0)} " +
                            "transactionMs=${"%.3f".format(java.util.Locale.ROOT, txMs)} " +
                            "appendQueueWaitMs=${"%.3f".format(java.util.Locale.ROOT, waitSample)} " +
                            "gateWaitMs=${"%.3f".format(java.util.Locale.ROOT, gateWaitSample)} " +
                            "appendPostGateMs=${"%.3f".format(java.util.Locale.ROOT, postReleaseSample)} " +
                            "appendTaskMs=${"%.3f".format(java.util.Locale.ROOT, writeSample)} " +
                            "appendEndToEndMs=${"%.3f".format(java.util.Locale.ROOT, endSample)} " +
                            "busyRetries=${busyRetries.get()} busyWaitMs=${busyWaitMs.get()} queuePeak=${queue.snapshot().peakInFlight} " +
                            "dbWal=${fileBytes(context, CirqaDatabase.DATABASE_NAME)} dirBefore=$dirBefore dirAfter=${directoryBytes(context.root)} " +
                            "pssKbBefore=$pssBefore pssKbAfter=$pssAfter scope=synthetic_sqlite_no_hardware"
                    )
                } finally {
                    queue.shutdown()
                    executor.shutdownNow()
                    try { liveStore.close() } catch (_: Throwable) { }
                    context.cleanup()
                }
            }
            println(
                "DB_GATE_TX_PROBE_SUMMARY samples=$rounds bulkRows=$bulkRows " +
                    "gateHoldMs[p50]=${"%.3f".format(java.util.Locale.ROOT, median(gateHolds))} " +
                    "transactionMs[p50]=${"%.3f".format(java.util.Locale.ROOT, median(txDurations))} " +
                    "gateWaitMs[p50]=${"%.3f".format(java.util.Locale.ROOT, median(gateWaits))} " +
                    "appendPostGateMs[p50]=${"%.3f".format(java.util.Locale.ROOT, median(postReleases))} " +
                    "appendQueueWaitMs[p50]=${"%.3f".format(java.util.Locale.ROOT, median(appendWaits))} " +
                    "appendTaskMs[p50]=${"%.3f".format(java.util.Locale.ROOT, median(appendWrites))} " +
                    "appendEndToEndMs[p50]=${"%.3f".format(java.util.Locale.ROOT, median(appendEndToEnd))} " +
                    "scope=synthetic_sqlite_no_hardware"
            )
        } catch (t: Throwable) {
            throw AssertionError("probe failed: ${t.message}", t)
        }
    }
}

package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseSqliteDiagnosticsReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun missingDatabaseReturnsReadableFailureDefaults() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-missing-").toFile()
        try {
            val data = DatabaseSqliteDiagnosticsReadPort(IsolatedContext(base, root)).read()
            assertEquals("Datenbank nicht lesbar", data.integrity)
            assertTrue(data.tableCounts.isEmpty())
            assertEquals(0L, data.databaseBytes)
            assertTrue(data.sampleIds.isEmpty())
            assertTrue(data.sourceHashes.isEmpty())
            assertFalse(data.databaseAvailable)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun readsIntegrityCountsIdsHashesAndSizesFromIsolatedDatabase() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val sha = "a".repeat(64)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                db.execSQL(
                    "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('d','heart_rate',1000,70,'bpm','sample-1')"
                )
                db.execSQL(
                    "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                    arrayOf(sha, "1", "fit/a.fit", "1000", "1", "1")
                )
                assertTrue(helper.insertLine(
                    """{"schema":1,"type":"reading","received_at_utc":"2026-12-22T12:00:00Z","service":6,"bpm":70}"""
                ))
            }

            val data = DatabaseSqliteDiagnosticsReadPort(context).read()

            assertEquals("ok", data.integrity)
            assertEquals(1L, data.tableCounts["events"])
            assertEquals(1L, data.tableCounts["observations"])
            assertEquals(1L, data.tableCounts["fit_sources"])
            assertEquals(0L, data.tableCounts["fit_observation_provenance"])
            assertEquals(0L, data.tableCounts["fit_device_metadata"])
            assertEquals(0L, data.tableCounts["raw_device_metadata"])
            assertEquals(0L, data.tableCounts["fit_unmapped_fields"])
            assertEquals(setOf("sample-1"), data.sampleIds)
            assertEquals(setOf(sha), data.sourceHashes)
            assertTrue(data.databaseAvailable)
            assertTrue(data.databaseBytes > 0L)
            assertEquals(
                File(context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path).length(),
                data.databaseBytes
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun reportsInconsistentFitReferencesWithoutChangingData() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-anomalies-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val sha = "b".repeat(64)
            val missingSha = "c".repeat(64)
            val dbFile = File(root, CirqaDatabase.DATABASE_NAME)
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                db.execSQL("CREATE TABLE observations(device_id TEXT, metric TEXT, measured_at_ms INTEGER, sample_id TEXT)")
                db.execSQL("CREATE TABLE fit_sources(source_sha256 TEXT)")
                db.execSQL(
                    "CREATE TABLE fit_observation_provenance(sample_id TEXT, device_id TEXT, metric TEXT, " +
                        "measured_at_ms INTEGER, source_sha256 TEXT)"
                )
                db.execSQL("INSERT INTO observations VALUES('d','heart_rate',1000,'s1')")
                db.execSQL("INSERT INTO observations VALUES('d','heart_rate',3000,'s3')")
                db.execSQL("INSERT INTO fit_sources VALUES('$sha')")
                db.execSQL("INSERT INTO fit_observation_provenance VALUES('s1','d','heart_rate',1000,'$sha')")
                db.execSQL("INSERT INTO fit_observation_provenance VALUES('s2','d','heart_rate',2000,'$sha')")
                db.execSQL("INSERT INTO fit_observation_provenance VALUES('s3','d','heart_rate',3000,'$missingSha')")
            }
            val before = dbFile.readBytes()

            val data = DatabaseSqliteDiagnosticsReadPort(context).read()

            assertEquals("ok", data.integrity)
            assertEquals(1L, data.tableCounts["fit_sources"])
            assertEquals(3L, data.tableCounts["fit_observation_provenance"])
            assertEquals(2L, data.tableCounts["observations"])
            assertEquals(setOf(sha), data.sourceHashes)
            assertEquals(setOf("s1", "s3"), data.sampleIds)
            assertTrue(data.sourceHashesAvailable)
            assertTrue(data.databaseAvailable)
            assertEquals(2L, data.fitReferenceAnomalies)
            assertTrue(before.contentEquals(dbFile.readBytes()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun brokenFitColumnsYieldUnknownInsteadOfZeroOrCrash() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-broken-schema-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val dbFile = File(root, CirqaDatabase.DATABASE_NAME)
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                db.execSQL("CREATE TABLE observations(device_id TEXT, metric TEXT, measured_at_ms INTEGER, sample_id TEXT)")
                db.execSQL("CREATE TABLE fit_sources(other_column TEXT)")
                db.execSQL("CREATE TABLE fit_observation_provenance(sample_id TEXT)")
            }

            val data = DatabaseSqliteDiagnosticsReadPort(context).read()

            assertEquals("ok", data.integrity)
            assertEquals(0L, data.tableCounts["fit_sources"])
            assertEquals(0L, data.tableCounts["fit_observation_provenance"])
            assertFalse(data.sourceHashesAvailable)
            assertFalse(data.databaseAvailable)
            assertNull(data.fitReferenceAnomalies)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun collectorReturnsBoundedRecorderDataWhileDatabaseReadIsBlocked() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-blocked-db-").toFile()
        val context = IsolatedContext(base, root)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val calls = AtomicReference(0)
        try {
            val firstStarted = System.nanoTime()
            val snapshot = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_000L,
                databaseReadTimeoutMs = 150L,
                databaseRead = {
                    calls.set(calls.get() + 1)
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    finished.countDown()
                    DatabaseDiagnosticsData(integrity = "ok")
                },
            )
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - firstStarted)
            assertTrue("entered blocking database read", entered.await(1, TimeUnit.SECONDS))
            assertTrue("export must be bounded despite blocked database read, took ${elapsedMs}ms", elapsedMs < 1_000L)
            assertTrue("blocked database read marked unknown: ${snapshot.dbIntegrity}", snapshot.dbIntegrity.contains("Zeitbudget"))
            assertTrue(snapshot.tableCounts.isEmpty())
            assertNotNull(snapshot.recorderQueue)
            assertTrue(snapshot.recorderQueue!!.contains("UNBEKANNT"))
            assertEquals(1, calls.get())

            val secondStarted = System.nanoTime()
            val second = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_001L,
                databaseReadTimeoutMs = 150L,
                databaseRead = { DatabaseDiagnosticsData(integrity = "ok") },
            )
            val secondMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - secondStarted)
            assertTrue("second export must not queue behind stuck database read, took ${secondMs}ms", secondMs < 1_000L)
            assertTrue("previously stuck check stays visible: ${second.dbIntegrity}",
                second.dbIntegrity.contains("vorherige Prüfung") || second.dbIntegrity.contains("Zeitbudget"))
            assertEquals("no second database read while previous one is blocked", 1, calls.get())
        } finally {
            release.countDown()
            finished.await(5, TimeUnit.SECONDS)
            // Wait until the shared single-worker executor has observed completion of the blocked probe,
            // so later tests in the same instrumentation process do not inherit a busy diagnostic worker.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var idle = false
            while (System.nanoTime() < deadline && !idle) {
                val probe = DiagnosticsCollector.collect(
                    context,
                    nowMs = 1_800_000_000_002L,
                    databaseReadTimeoutMs = 150L,
                    databaseRead = { DatabaseDiagnosticsData(integrity = "ok") },
                )
                idle = probe.dbIntegrity == "ok"
                if (!idle) Thread.sleep(10)
            }
            assertTrue("diagnostic database worker must return to idle", idle)
            root.deleteRecursively()
        }
    }

    @Test fun databaseFilesReportsMainAndWalByteSizes() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "database-files-").toFile()
        try {
            val context = IsolatedContext(base, root)
            assertEquals(DatabaseFileSizes(0L, 0L), DatabaseFiles.sizes(context))
            val databaseFile = DatabaseFiles.sqliteFile(context)
            databaseFile.parentFile?.mkdirs()
            databaseFile.writeBytes(ByteArray(12))
            File(databaseFile.path + "-wal").writeBytes(ByteArray(3))
            assertEquals(DatabaseFileSizes(12L, 3L), DatabaseFiles.sizes(context))
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * AP2.3 test-only probe: characterize Android SQLite CancellationSignal behavior for the actual
     * diagnostic query shapes on a synthetic database. It intentionally logs outcomes instead of
     * asserting a timing window for operations that may finish before the cancel delay; the product
     * read port is not changed by this probe.
     */
    @Test fun cancellationSignalProbeAcrossActualDiagnosticQueries() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-cancel-queries-").toFile()
        val dbFile = File(root, CirqaDatabase.DATABASE_NAME)
        try {
            val buildStarted = SystemClock.elapsedRealtime()
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                db.beginTransaction()
                try {
                    db.execSQL("CREATE TABLE observations(id INTEGER PRIMARY KEY, device_id TEXT, metric TEXT, " +
                        "measured_at_ms INTEGER, value REAL, unit TEXT, sample_id TEXT)")
                    db.execSQL("CREATE TABLE fit_sources(id INTEGER PRIMARY KEY, source_sha256 TEXT)")
                    db.execSQL("CREATE TABLE fit_observation_provenance(id INTEGER PRIMARY KEY, sample_id TEXT, " +
                        "device_id TEXT, metric TEXT, measured_at_ms INTEGER, source_sha256 TEXT)")
                    db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY)")
                    db.execSQL("CREATE TABLE fit_device_metadata(id INTEGER PRIMARY KEY)")
                    db.execSQL("CREATE TABLE raw_device_metadata(id INTEGER PRIMARY KEY)")
                    db.execSQL("CREATE TABLE fit_unmapped_fields(id INTEGER PRIMARY KEY)")
                    db.execSQL(
                        "WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<1000) " +
                            "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) " +
                            "SELECT 'd','heart_rate', a.x + (b.x-1)*1000, 70, 'bpm', " +
                            "'sample-' || printf('%064d', a.x + (b.x-1)*1000) " +
                            "FROM n a CROSS JOIN n b WHERE a.x + (b.x-1)*1000 <= 200000"
                    )
                    db.execSQL(
                        "WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<1000) " +
                            "INSERT INTO fit_sources(source_sha256) SELECT 'sha-' || printf('%060d', a.x + (b.x-1)*1000) " +
                            "FROM n a CROSS JOIN n b WHERE a.x + (b.x-1)*1000 <= 10000"
                    )
                    db.execSQL(
                        "INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256) " +
                            "SELECT sample_id,'d','heart_rate',measured_at_ms, " +
                            "'sha-' || printf('%060d', ((id - 1) % 10000) + 1) FROM observations"
                    )
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            Log.i(PROBE_TAG, "syntheticDb built in ${SystemClock.elapsedRealtime() - buildStarted}ms, size=${dbFile.length()}B")

            val queries = linkedMapOf(
                "quick_check" to "PRAGMA quick_check",
                "count_observations" to "SELECT COUNT(*) FROM observations",
                "table_list" to "SELECT name FROM sqlite_master WHERE type='table'",
                "sample_id_scan" to "SELECT sample_id FROM observations WHERE sample_id != ''",
                "source_sha_scan" to "SELECT source_sha256 FROM fit_sources",
                "orphan_observations" to
                    "SELECT COUNT(*) FROM fit_observation_provenance p " +
                        "LEFT JOIN observations o ON o.device_id = p.device_id AND o.metric = p.metric " +
                        "AND o.measured_at_ms = p.measured_at_ms AND o.sample_id = p.sample_id " +
                        "WHERE o.sample_id IS NULL",
                "orphan_sources" to
                    "SELECT COUNT(*) FROM fit_observation_provenance p " +
                        "LEFT JOIN fit_sources s ON s.source_sha256 = p.source_sha256 " +
                        "WHERE s.source_sha256 IS NULL",
            )
            for ((label, sql) in queries) {
                probeReadOnlyQuery(dbFile, label, sql, cancelDelayMs = 20L)
            }
            // Cancel during Java cursor iteration across multiple cursor windows.
            val db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                val signal = CancellationSignal()
                val cursor = db.rawQuery("SELECT sample_id FROM observations WHERE sample_id != ''", null, signal)
                try {
                    assertTrue("cursor has first row", cursor.moveToFirst())
                    signal.cancel()
                    val t0 = SystemClock.elapsedRealtime()
                    var rows = 1
                    val outcome = try {
                        while (cursor.moveToNext()) rows++
                        "completed rows=$rows"
                    } catch (e: Exception) {
                        "threw ${e.javaClass.simpleName}: ${e.message?.take(80)} afterRows=$rows"
                    }
                    Log.i(PROBE_TAG, "cursor_iteration afterCancelMs=${SystemClock.elapsedRealtime() - t0} $outcome")
                } finally {
                    runCatching { cursor.close() }
                }
            } finally {
                db.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun probeReadOnlyQuery(dbFile: File, label: String, sql: String, cancelDelayMs: Long) {
        val db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val signal = CancellationSignal()
            val started = CountDownLatch(1)
            val done = CountDownLatch(1)
            val elapsedMs = AtomicLong(-1L)
            val outcome = AtomicReference("not-started")
            val thread = Thread({
                val t0 = SystemClock.elapsedRealtime()
                started.countDown()
                try {
                    db.rawQuery(sql, null, signal).use { cursor ->
                        if (cursor.moveToFirst()) {
                            val value = if (cursor.columnCount > 0) cursor.getString(0) else "row"
                            outcome.set("completed value=${value?.take(24)}")
                        } else {
                            outcome.set("completed empty")
                        }
                    }
                } catch (e: Exception) {
                    outcome.set("threw ${e.javaClass.simpleName}: ${e.message?.take(80)}")
                } finally {
                    elapsedMs.set(SystemClock.elapsedRealtime() - t0)
                    done.countDown()
                }
            }, "probe-$label")
            thread.start()
            assertTrue("probe $label did not start", started.await(2, TimeUnit.SECONDS))
            Thread.sleep(cancelDelayMs)
            val cancelStarted = SystemClock.elapsedRealtime()
            signal.cancel()
            val cancelCallMs = SystemClock.elapsedRealtime() - cancelStarted
            assertTrue("probe $label did not finish", done.await(20, TimeUnit.SECONDS))
            Log.i(PROBE_TAG,
                "$label cancelDelayMs=$cancelDelayMs cancelCallMs=$cancelCallMs elapsedMs=${elapsedMs.get()} outcome=${outcome.get()}")
        } finally {
            db.close()
        }
    }

    private companion object {
        const val PROBE_TAG = "DIAG_CANCEL_QUERIES"
    }
}

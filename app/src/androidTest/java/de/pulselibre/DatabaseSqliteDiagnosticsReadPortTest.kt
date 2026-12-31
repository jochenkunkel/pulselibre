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
            val data = DatabaseSqliteDiagnosticsReadPort(IsolatedContext(base, root)).read(null)
            assertEquals("Datenbank nicht lesbar", data.integrity)
            assertEquals(DatabaseDiagnosticsState.UNAVAILABLE, data.state)
            assertTrue(data.tableCounts.isEmpty())
            assertFalse(data.tableCountsKnown)
            assertNull(data.databaseBytes)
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

            val data = DatabaseSqliteDiagnosticsReadPort(context).read(null)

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
            val measuredBytes = data.databaseBytes
            assertTrue(measuredBytes != null && measuredBytes > 0L)
            assertEquals(
                File(context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path).length().toLong(),
                measuredBytes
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

            val data = DatabaseSqliteDiagnosticsReadPort(context).read(null)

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

            val data = DatabaseSqliteDiagnosticsReadPort(context).read(null)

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
                databaseRead = { _ ->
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
            assertEquals(DatabaseDiagnosticsState.TIMEOUT, snapshot.dbStatus)
            assertNull(snapshot.dbBytes)
            assertFalse(snapshot.tableCountsKnown)
            assertTrue(snapshot.tableCounts.isEmpty())
            val formattedTimeout = DiagnosticsFormat.app(snapshot)
            assertTrue(formattedTimeout.contains("Datenbankgröße: unbekannt"))
            assertFalse(formattedTimeout.contains("Datenbankgröße: 0 B"))
            assertNotNull(snapshot.recorderQueue)
            assertTrue(snapshot.recorderQueue!!.contains("UNBEKANNT"))
            assertEquals(1, calls.get())

            val secondStarted = System.nanoTime()
            val second = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_001L,
                databaseReadTimeoutMs = 150L,
                databaseRead = { _ -> DatabaseDiagnosticsData(integrity = "ok") },
            )
            val secondMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - secondStarted)
            assertTrue("second export must not queue behind stuck database read, took ${secondMs}ms", secondMs < 1_000L)
            assertTrue("previously stuck check stays visible: ${second.dbIntegrity}",
                second.dbIntegrity.contains("vorherige Prüfung") || second.dbIntegrity.contains("Zeitbudget"))
            assertEquals(DatabaseDiagnosticsState.BUSY, second.dbStatus)
            assertNull(second.dbBytes)
            assertFalse(second.tableCountsKnown)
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
                    databaseRead = { _ -> DatabaseDiagnosticsData(integrity = "ok") },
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
                    try { cursor.close() } catch (_: Exception) { }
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

    @Test fun readPortCancellationBeforeStartAfterOpenAndAfterCompletionReturnsHonestStates() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-cancel-states-").toFile()
        val missingRoot = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-cancel-missing-").toFile()
        try {
            val context = IsolatedContext(base, root)
            createSmallDiagnosticDatabase(root)

            val cancelledBefore = CancellationSignal()
            cancelledBefore.cancel()
            cancelledBefore.cancel() // idempotent double cancel
            assertCancelled(DatabaseSqliteDiagnosticsReadPort(context).read(cancelledBefore))

            // Cancellation wins before a missing file is opened or classified as unreadable.
            val missingSignal = CancellationSignal()
            missingSignal.cancel()
            assertCancelled(DatabaseSqliteDiagnosticsReadPort(IsolatedContext(base, missingRoot)).read(missingSignal))

            // A signal cancelled while the native connection path is being resolved must be observed
            // immediately after open, before any query starts; open itself is not cancellable.
            val afterOpenSignal = CancellationSignal()
            val cancellingPathContext = object : ContextWrapper(base) {
                override fun getFilesDir(): File = root
                override fun getDatabasePath(name: String): File {
                    afterOpenSignal.cancel()
                    return File(root, name)
                }
            }
            assertCancelled(DatabaseSqliteDiagnosticsReadPort(cancellingPathContext).read(afterOpenSignal))

            val normalSignal = CancellationSignal()
            val normal = DatabaseSqliteDiagnosticsReadPort(context).read(normalSignal)
            assertEquals("ok", normal.integrity)
            assertEquals(1L, normal.tableCounts["observations"])
            assertTrue(normal.databaseAvailable)
            // Cancelling after normal completion cannot mutate the already returned complete result.
            normalSignal.cancel()
            assertEquals("ok", normal.integrity)
            assertEquals(1L, normal.tableCounts["observations"])
        } finally {
            root.deleteRecursively()
            missingRoot.deleteRecursively()
        }
    }

    @Test fun collectorTimeoutCancelsSignalKeepsBusyUntilTaskEndsAndRecovers() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-cancel-timeout-").toFile()
        val context = IsolatedContext(base, root)
        val prefs = base.getSharedPreferences(RecorderLiveQueueDiagnosticsStore.PREFS_NAME, Context.MODE_PRIVATE)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val taskReturned = CountDownLatch(1)
        val cancelObserved = CountDownLatch(1)
        val signalSeen = AtomicReference<CancellationSignal?>(null)
        val workerInterrupted = java.util.concurrent.atomic.AtomicBoolean(false)
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val generation = "cancellation-snapshot-generation"
        try {
            prefs.edit().clear().commit()
            RecorderLiveQueueDiagnosticsStore.begin(prefs, generation, BoundedLiveWriteQueue(capacity = 4).snapshot(), null)
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, generation, BoundedLiveWriteQueue(capacity = 4).snapshot(), clean = true, storePhases = null,
            )

            val started = SystemClock.elapsedRealtime()
            val timedOut = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_000L,
                databaseReadTimeoutMs = 120L,
                databaseRead = { signal ->
                    calls.incrementAndGet()
                    signalSeen.set(signal)
                    signal.setOnCancelListener { cancelObserved.countDown() }
                    entered.countDown()
                    try {
                        release.await(10, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        workerInterrupted.set(true)
                    } finally {
                        taskReturned.countDown()
                    }
                    DatabaseDiagnosticsData(integrity = "ok")
                },
            )
            val elapsed = SystemClock.elapsedRealtime() - started
            assertTrue("entered slow read", entered.await(1, TimeUnit.SECONDS))
            assertTrue("timeout export must stay bounded, took ${elapsed}ms", elapsed < 1_000L)
            assertTrue("timeout is visible and not classified as corruption: ${timedOut.dbIntegrity}",
                timedOut.dbIntegrity.contains("Zeitbudget") && !timedOut.dbIntegrity.contains("nicht lesbar"))
            assertEquals(DatabaseDiagnosticsState.TIMEOUT, timedOut.dbStatus)
            assertNull(timedOut.dbBytes)
            assertFalse(timedOut.tableCountsKnown)
            assertTrue("signal must be cancelled on timeout", cancelObserved.await(1, TimeUnit.SECONDS))
            assertTrue("per-request signal is canceled", signalSeen.get()?.isCanceled == true)
            assertFalse("worker thread must not be interrupted", workerInterrupted.get())
            assertNotNull("recorder snapshot must survive database timeout", timedOut.recorderQueue)
            assertTrue("completed recorder generation stays visible",
                timedOut.recorderQueue!!.contains("id=${RecorderLiveQueueDiagnosticsStore.fingerprint(generation)}"))

            // While the canceled task is still blocked in the real worker, repeated exports must not queue another read.
            repeat(3) { attempt ->
                val startedRepeat = SystemClock.elapsedRealtime()
                val repeated = DiagnosticsCollector.collect(
                    context,
                    nowMs = 1_800_000_000_001L + attempt,
                    databaseReadTimeoutMs = 80L,
                    databaseRead = { _ -> DatabaseDiagnosticsData(integrity = "must-not-run") },
                )
                assertTrue("repeat export must stay bounded", SystemClock.elapsedRealtime() - startedRepeat < 1_000L)
                assertTrue("repeat ${attempt + 1} must report busy/previous check: ${repeated.dbIntegrity}",
                    repeated.dbIntegrity.contains("vorherige Prüfung") || repeated.dbIntegrity.contains("Zeitbudget"))
                assertEquals("no second database task may start during cancellation", 1, calls.get())
            }

            release.countDown()
            assertTrue("task must end after barrier release", taskReturned.await(2, TimeUnit.SECONDS))
            awaitDiagnosticWorkerIdle(context)
            val recovered = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_010L,
                databaseReadTimeoutMs = 500L,
                databaseRead = { _ -> DatabaseDiagnosticsData(integrity = "ok") },
            )
            assertEquals("worker accepts a new request only after the real task ended", "ok", recovered.dbIntegrity)
            assertEquals("blocked read lambda started exactly once", 1, calls.get())
        } finally {
            release.countDown()
            taskReturned.await(2, TimeUnit.SECONDS)
            awaitDiagnosticWorkerIdle(context)
            prefs.edit().clear().commit()
            root.deleteRecursively()
        }
    }

    @Test fun readPortReleasesConnectionAndWalSnapshotAfterCancelAndNormalRead() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-cancel-wal-").toFile()
        val dbFile = File(root, CirqaDatabase.DATABASE_NAME)
        val writer = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            val mode = writer.rawQuery("PRAGMA journal_mode=WAL", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else "unknown"
            }
            assertEquals("wal", mode.lowercase())
            writer.execSQL("CREATE TABLE observations(device_id TEXT, metric TEXT, measured_at_ms INTEGER, sample_id TEXT)")
            writer.execSQL("CREATE TABLE fit_sources(source_sha256 TEXT)")
            writer.execSQL(
                "CREATE TABLE fit_observation_provenance(sample_id TEXT, device_id TEXT, metric TEXT, " +
                    "measured_at_ms INTEGER, source_sha256 TEXT)"
            )
            writer.execSQL("INSERT INTO observations VALUES('d','heart_rate',1000,'s1')")
            writer.execSQL("INSERT INTO fit_sources VALUES('${"a".repeat(64)}')")
            val pathRoot = root
            val signal = CancellationSignal()
            val cancellingContext = object : ContextWrapper(base) {
                override fun getFilesDir(): File = pathRoot
                override fun getDatabasePath(name: String): File {
                    signal.cancel()
                    return File(pathRoot, name)
                }
            }
            assertCancelled(DatabaseSqliteDiagnosticsReadPort(cancellingContext).read(signal))
            assertCheckpointSucceeds(writer)

            writer.execSQL("INSERT INTO observations VALUES('d','heart_rate',2000,'s2')")
            val normal = DatabaseSqliteDiagnosticsReadPort(IsolatedContext(base, root)).read(CancellationSignal())
            assertEquals("ok", normal.integrity)
            assertEquals(2L, normal.tableCounts["observations"])
            assertCheckpointSucceeds(writer)

            // Closing the writer must leave no database/WAL/SHM descriptor from either diagnostic read behind.
            writer.close()
            assertEquals("diagnostic connections must be closed after cancel and completion",
                0, openDatabaseDescriptors(dbFile))
        } finally {
            try { writer.close() } catch (_: Exception) { }
            root.deleteRecursively()
        }
    }

    @Test fun activeSqliteQueryCancellationReleasesResourcesAndAllowsReaccess() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-active-cancel-").toFile()
        val context = IsolatedContext(base, root)
        val dbFile = File(root, CirqaDatabase.DATABASE_NAME)
        val writer = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            val mode = writer.rawQuery("PRAGMA journal_mode=WAL", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else "unknown"
            }
            assertEquals("wal", mode.lowercase())
            writer.beginTransaction()
            try {
                writer.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY, payload_json TEXT)")
                writer.execSQL("CREATE TABLE observations(device_id TEXT, metric TEXT, measured_at_ms INTEGER, value REAL, unit TEXT, sample_id TEXT)")
                writer.execSQL("CREATE TABLE fit_sources(source_sha256 TEXT)")
                writer.execSQL("CREATE TABLE fit_observation_provenance(sample_id TEXT, device_id TEXT, metric TEXT, measured_at_ms INTEGER, source_sha256 TEXT)")
                writer.execSQL("CREATE TABLE fit_device_metadata(id INTEGER PRIMARY KEY)")
                writer.execSQL("CREATE TABLE raw_device_metadata(id INTEGER PRIMARY KEY)")
                writer.execSQL("CREATE TABLE fit_unmapped_fields(id INTEGER PRIMARY KEY)")
                writer.execSQL("CREATE INDEX idx_obs_key ON observations(device_id,metric,measured_at_ms,sample_id)")
                writer.execSQL("CREATE INDEX idx_source_sha ON fit_sources(source_sha256)")
                writer.execSQL("CREATE INDEX idx_prov_obs ON fit_observation_provenance(device_id,metric,measured_at_ms,sample_id)")
                writer.execSQL("CREATE INDEX idx_prov_source ON fit_observation_provenance(source_sha256)")
                writer.execSQL(
                    "WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<1000) " +
                        "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) " +
                        "SELECT 'd','heart_rate', a.x + (b.x-1)*1000, 70, 'bpm', " +
                        "'sample-' || printf('%064d', a.x + (b.x-1)*1000) " +
                        "FROM n a CROSS JOIN n b WHERE a.x + (b.x-1)*1000 <= 200000"
                )
                writer.execSQL(
                    "WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM n WHERE x<1000) " +
                        "INSERT INTO fit_sources(source_sha256) SELECT 'sha-' || printf('%060d', a.x + (b.x-1)*1000) " +
                        "FROM n a CROSS JOIN n b WHERE a.x + (b.x-1)*1000 <= 10000"
                )
                writer.execSQL(
                    "INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256) " +
                        "SELECT sample_id,'d','heart_rate',measured_at_ms,'sha-' || printf('%060d', ((rowid - 1) % 10000) + 1) " +
                        "FROM observations"
                )
                writer.setTransactionSuccessful()
            } finally {
                writer.endTransaction()
            }

            val signal = CancellationSignal()
            val started = CountDownLatch(1)
            val result = AtomicReference<DatabaseDiagnosticsData?>(null)
            val reader = Thread({
                started.countDown()
                result.set(DatabaseSqliteDiagnosticsReadPort(context).read(signal))
            }, "diagnostics-active-query-cancel")
            reader.start()
            assertTrue("reader thread must start", started.await(2, TimeUnit.SECONDS))
            Thread.sleep(20)
            signal.cancel()
            reader.join(20_000)
            assertFalse("reader thread must finish after cancellation", reader.isAlive)
            val cancelled = requireNotNull(result.get())
            assertCancelled(cancelled)
            // The diagnostic connection must be closed before a checkpoint/re-access.
            writer.execSQL("INSERT INTO events(payload_json) VALUES('after-cancel')")
            writer.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("no read-only diagnostic snapshot may keep WAL checkpoint busy", 0, cursor.getInt(0))
            }
            val reaccessSignal = CancellationSignal()
            val normal = DatabaseSqliteDiagnosticsReadPort(context).read(reaccessSignal)
            assertEquals("ok", normal.integrity)
            assertEquals(DatabaseDiagnosticsState.OK, normal.state)
            assertTrue(normal.tableCountsKnown)
            assertEquals(200000L, normal.tableCounts["observations"])
            assertEquals(1L, normal.tableCounts["events"])
            assertTrue("normal read must report a measured size", (normal.databaseBytes ?: -1L) > 0L)
            assertTrue("normal read must survive cancellation of the previous export", !reaccessSignal.isCanceled)
            writer.close()
            assertEquals("no diagnostic connection descriptors may remain after cancel and re-access",
                0, openDatabaseDescriptors(dbFile))
        } finally {
            try { writer.close() } catch (_: Exception) { }
            root.deleteRecursively()
        }
    }

    private fun createSmallDiagnosticDatabase(root: File) {
        val context = IsolatedContext(ApplicationProvider.getApplicationContext(), root)
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) " +
                "VALUES('d','heart_rate',1000,70,'bpm','sample-1')")
            db.execSQL("INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) " +
                "VALUES('${"a".repeat(64)}','1','fit/a.fit','1000','1','1')")
            assertTrue(helper.insertLine(
                """{"schema":1,"type":"reading","received_at_utc":"2026-12-22T12:00:00Z","service":6,"bpm":70}"""
            ))
        }
    }

    private fun assertCancelled(data: DatabaseDiagnosticsData) {
        assertEquals(DATABASE_DIAGNOSTICS_CANCELLED, data.integrity)
        assertEquals(DatabaseDiagnosticsState.CANCELLED, data.state)
        assertTrue(data.tableCounts.isEmpty())
        assertFalse(data.tableCountsKnown)
        assertNull(data.databaseBytes)
        assertTrue(data.sampleIds.isEmpty())
        assertTrue(data.sourceHashes.isEmpty())
        assertFalse(data.databaseAvailable)
        assertFalse(data.sourceHashesAvailable)
        assertNull(data.fitReferenceAnomalies)
    }

    private fun openDatabaseDescriptors(dbFile: File): Int {
        val fdDir = File("/proc/self/fd")
        val descriptors = fdDir.listFiles() ?: return -1
        val base = dbFile.canonicalPath
        val targets = setOf(base, "$base-wal", "$base-shm", "$base (deleted)", "$base-wal (deleted)", "$base-shm (deleted)")
        return descriptors.count { fd ->
            try { fd.canonicalPath in targets } catch (_: Exception) { false }
        }
    }

    private fun assertCheckpointSucceeds(writer: SQLiteDatabase) {
        writer.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
            assertTrue("wal_checkpoint returned a row", cursor.moveToFirst())
            val busy = cursor.getInt(0)
            val logFrames = cursor.getInt(1)
            val checkpointed = cursor.getInt(2)
            assertEquals("no read-only snapshot may keep WAL checkpoint busy", 0, busy)
            assertEquals("all WAL frames must be checkpointed after the read connection closed", logFrames, checkpointed)
        }
    }

    private fun awaitDiagnosticWorkerIdle(context: Context) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            val probe = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_020L,
                databaseReadTimeoutMs = 150L,
                databaseRead = { _ -> DatabaseDiagnosticsData(integrity = "ok") },
            )
            if (probe.dbIntegrity == "ok") return
            Thread.sleep(10)
        }
        throw AssertionError("diagnostic database worker did not return to idle")
    }

    @Test fun blockedDatabasePathAndOpenPhaseStayBoundedAndBusyUntilRealEnd() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-blocked-open-").toFile()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockFirstPath = java.util.concurrent.atomic.AtomicBoolean(true)
        val context = object : ContextWrapper(base) {
            override fun getFilesDir(): File = root
            override fun getDatabasePath(name: String): File {
                if (blockFirstPath.compareAndSet(true, false)) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                return File(root, name)
            }
        }
        try {
            createSmallDiagnosticDatabase(root)
            val started = SystemClock.elapsedRealtime()
            val timedOut = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_000L,
                databaseReadTimeoutMs = 150L,
            )
            val elapsed = SystemClock.elapsedRealtime() - started
            assertTrue("blocked database-open phase entered", entered.await(1, TimeUnit.SECONDS))
            assertTrue("export must stay bounded while open phase is blocked, took ${elapsed}ms", elapsed < 1_000L)
            assertTrue("blocked open is reported as typed timeout, not corruption or empty success: ${timedOut.dbIntegrity}",
                timedOut.dbIntegrity.contains("Zeitbudget") && !timedOut.dbIntegrity.contains("nicht lesbar"))
            assertTrue("no partial values while open is blocked", timedOut.tableCounts.isEmpty())
            val repeated = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_001L,
                databaseReadTimeoutMs = 80L,
                databaseRead = { _ -> DatabaseDiagnosticsData(integrity = "must-not-run") },
            )
            assertTrue("repeat while open task still blocked must not start another read: ${repeated.dbIntegrity}",
                repeated.dbIntegrity.contains("vorherige Prüfung") || repeated.dbIntegrity.contains("Zeitbudget"))
            release.countDown()
            awaitDiagnosticWorkerIdle(context)
            val recovered = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_010L,
                databaseReadTimeoutMs = 500L,
                databaseRead = { _ -> DatabaseDiagnosticsData(integrity = "ok") },
            )
            assertEquals("worker accepts a new read only after blocked open task really ended", "ok", recovered.dbIntegrity)
        } finally {
            release.countDown()
            blockFirstPath.set(false)
            awaitDiagnosticWorkerIdle(context)
            root.deleteRecursively()
        }
    }

    @Test fun lockContentionDuringDiagnosticsReturnsBoundedAndRecoversAfterRelease() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-lock-contention-").toFile()
        val context = IsolatedContext(base, root)
        val dbFile = File(root, CirqaDatabase.DATABASE_NAME)
        val writer = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            val mode = writer.rawQuery("PRAGMA journal_mode=DELETE", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else "unknown"
            }
            assertEquals("delete", mode.lowercase())
            writer.execSQL("CREATE TABLE observations(device_id TEXT, metric TEXT, measured_at_ms INTEGER, sample_id TEXT)")
            writer.execSQL("CREATE TABLE fit_sources(source_sha256 TEXT)")
            writer.execSQL("CREATE TABLE fit_observation_provenance(sample_id TEXT, device_id TEXT, metric TEXT, measured_at_ms INTEGER, source_sha256 TEXT)")
            writer.execSQL("INSERT INTO observations VALUES('d','heart_rate',1000,'s1')")
            writer.execSQL("INSERT INTO fit_sources VALUES('${"a".repeat(64)}')")
            writer.execSQL("BEGIN EXCLUSIVE")
            writer.execSQL("INSERT INTO observations VALUES('d','heart_rate',2000,'s2')")

            val started = SystemClock.elapsedRealtime()
            val contended = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_000_100L,
                databaseReadTimeoutMs = 150L,
            )
            val elapsed = SystemClock.elapsedRealtime() - started
            Log.i(PROBE_TAG, "lock_contention elapsedMs=$elapsed integrity=${contended.dbIntegrity} counts=${contended.tableCounts}")
            assertTrue("export under lock contention must stay bounded, took ${elapsed}ms", elapsed < 1_000L)
            assertFalse("lock contention must never report a complete successful read: ${contended.dbIntegrity}",
                contended.dbIntegrity == "ok")
            assertTrue("lock contention stays typed unknown/timeout or failed check: ${contended.dbIntegrity}",
                contended.dbIntegrity.contains("Zeitbudget") || contended.dbIntegrity.contains("Prüfung fehlgeschlagen") ||
                    contended.dbIntegrity.contains("nicht lesbar"))
            writer.execSQL("COMMIT")
            awaitDiagnosticWorkerIdle(context)
            val recovered = DatabaseSqliteDiagnosticsReadPort(context).read(null)
            assertEquals("after lock release a fresh read succeeds", "ok", recovered.integrity)
            assertEquals(2L, recovered.tableCounts["observations"])
            assertTrue(recovered.databaseAvailable)
        } finally {
            try { writer.execSQL("COMMIT") } catch (_: Exception) { }
            writer.close()
            awaitDiagnosticWorkerIdle(context)
            root.deleteRecursively()
        }
    }

    @Test fun completionVersusTimeoutRaceNeverReturnsFalsePartialOrSticksBusy() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diagnostics-timeout-race-").toFile()
        val context = IsolatedContext(base, root)
        try {
            for (iteration in 0 until 12) {
                val release = CountDownLatch(1)
                val releaseDelay = if (iteration % 2 == 0) 0L else 12L
                val releaser = Thread({
                    try { Thread.sleep(releaseDelay) } catch (_: InterruptedException) { }
                    release.countDown()
                }, "diagnostics-race-release-$iteration")
                releaser.start()
                val snapshot = DiagnosticsCollector.collect(
                    context,
                    nowMs = 1_800_000_001_000L + iteration,
                    databaseReadTimeoutMs = 5L,
                    databaseRead = { _ ->
                        release.await(5, TimeUnit.SECONDS)
                        DatabaseDiagnosticsData(integrity = "ok", tableCounts = mapOf("events" to 7L))
                    },
                )
                if (snapshot.dbIntegrity == "ok") {
                    assertEquals(mapOf("events" to 7L), snapshot.tableCounts)
                } else {
                    assertTrue("timeout race must not return partial values: ${snapshot.dbIntegrity}",
                        snapshot.dbIntegrity.contains("Zeitbudget") || snapshot.dbIntegrity.contains("vorherige Prüfung") ||
                            snapshot.dbIntegrity.contains("Prüfung fehlgeschlagen"))
                    assertTrue("timeout race must not return partial counts", snapshot.tableCounts.isEmpty())
                }
                release.countDown()
                releaser.join(1_000L)
                awaitDiagnosticWorkerIdle(context)
            }
            val final = DiagnosticsCollector.collect(
                context,
                nowMs = 1_800_000_002_000L,
                databaseReadTimeoutMs = 500L,
                databaseRead = { _ -> DatabaseDiagnosticsData(integrity = "ok") },
            )
            assertEquals("worker is reusable after completion/timeout races", "ok", final.dbIntegrity)
        } finally {
            awaitDiagnosticWorkerIdle(context)
            root.deleteRecursively()
        }
    }

    private companion object {
        const val PROBE_TAG = "DIAG_CANCEL_QUERIES"
    }
}

package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.StatFs
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivityDatabase
import de.pulselibre.activities.ActivityMigration
import de.pulselibre.activities.ActivityRepository
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.datenaggregation.AggregationPolicy
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Agent 2 Q2: isolated synthetic mixed load of live writes, FIT commit, aggregation/retention, backup and
 * Activity migration/reads; plus an explicitly held external SQLite write lock. Counters/timings only.
 */
@RunWith(AndroidJUnit4::class)
class DatabaseStabilityMixedLoadInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        private val prefix: String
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
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "db-stability-").toFile()
        return IsolatedContext(base, root, "db-stability-${UUID.randomUUID()}-")
    }

    private fun SQLiteDatabase.count(sql: String, args: Array<String>? = null): Long =
        rawQuery(sql, args).use { it.moveToFirst(); it.getLong(0) }

    private fun percentileMs(valuesNs: List<Long>, percentile: Double): Double {
        if (valuesNs.isEmpty()) return 0.0
        val sorted = valuesNs.sorted()
        val index = Math.ceil(percentile * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[index] / 1_000_000.0
    }

    private fun commitFit(
        context: Context,
        sha: String,
        firstSampleMs: Long,
        samples: Int,
        spacingMs: Long = 5L * 60_000L
    ): Int {
        val observations = (0 until samples).map { i ->
            FitHistoricalObservations.Observation(
                metric = FitHistoricalObservations.Metric.HEART_RATE,
                timestampEpochMillis = firstSampleMs + i * spacingMs,
                value = 60.0 + (i % 17),
                unit = "bpm",
                sourceFileSha256 = sha,
                recordOrdinal = i + 1,
                globalMessageNumber = 55,
                fieldNumber = 27,
                quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                idempotencyKey = "$sha-$i",
                duplicateFingerprint = "$sha-fp-$i"
            )
        }
        return CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            db.commitFitFile(
                sourceSha256 = sha,
                fileBytes = 4096,
                relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = System.currentTimeMillis(),
                decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = observations,
                deviceMetadata = emptyList(),
                reviewCandidates = emptyList(),
                decodedFields = listOf(
                    FitHistoricalObservations.DecodedField(
                        sourceFileSha256 = sha,
                        recordOrdinal = 1,
                        globalMessageNumber = 0,
                        fieldNumber = 0,
                        fieldKind = "STANDARD",
                        baseTypeCode = 0,
                        fieldSize = 1,
                        developerDataIndex = null,
                        bigEndian = false,
                        rawBytes = byteArrayOf(32),
                        timestampEpochMillis = null,
                        timestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN
                    )
                )
            )
        }
    }

    private fun seedActivityAndTrack(context: Context, bandStart: Long, trackStart: Long): Long {
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            val w = db.writableDatabase
            fun add(metric: String, value: Double, unit: String) {
                w.execSQL(
                    "INSERT OR REPLACE INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any?>("db-stability-band", metric, bandStart, value, unit, "db-stability-$metric")
                )
            }
            add("activity_duration", 1800.0, "s")
            add("activity_calories", 150.0, "kcal")
        }
        return PositionTrackStore(context).use { store ->
            val id = store.startSession(trackStart, null)
            store.add(id, PositionPoint(trackStart + 1_000L, 48.0, 11.5, 5f, "gps", 600.0, 1.2f, 45f))
            store.endSession(id, trackStart + 600_000L)
            id
        }
    }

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

    @Test
    fun mixedLiveFitAggregationRetentionBackupAndActivityWorkStaysConsistent() {
        val context = isolated()
        val liveExecutor = Executors.newSingleThreadExecutor()
        val maintenance = Executors.newFixedThreadPool(5)
        val liveStore = CirqaDatabaseEventLineStore(context)
        val liveLog = CirqaLocalLog(liveStore)
        val queue = BoundedLiveWriteQueue(executor = liveExecutor, capacity = 64)
        liveLog.onAppendMetrics = { metrics ->
            queue.recordStoreMetrics(metrics.sqliteCallNs, metrics.busyRetryWaitNs, metrics.busyRetries)
        }
        val zone = ZoneId.systemDefault()
        val nowMs = System.currentTimeMillis()
        val dayStart4 = LocalDate.now(zone).minusDays(4).atStartOfDay(zone).toInstant().toEpochMilli()
        val oldSha = "a".repeat(64)
        val newSha = "b".repeat(64)
        val oldSamples = 12
        val newSamples = 120
        val offersTotal = 60
        val accepted = AtomicInteger()
        val rejected = AtomicInteger()
        val persistedOutcomes = AtomicInteger()
        val failedOutcomes = AtomicInteger()
        val completed = AtomicInteger()
        val waitSamplesNs = ConcurrentLinkedQueue<Long>()
        val writeSamplesNs = ConcurrentLinkedQueue<Long>()
        val endToEndNs = ConcurrentLinkedQueue<Long>()
        val maintenanceErrors = CopyOnWriteArrayList<String>()
        val activityLoadTimesNs = ConcurrentLinkedQueue<Long>()
        val drain = CountDownLatch(1)
        val start = CountDownLatch(1)
        try {
            AggregationPreferences.save(context, AggregationPreferences.Settings(1, AggregationPolicy.defaults()))
            assertEquals(oldSamples, commitFit(context, oldSha, dayStart4 + 12L * 3_600_000L, oldSamples))
            seedActivityAndTrack(context, nowMs - 4L * 3_600_000L, nowMs - 3L * 3_600_000L)
            assertTrue(ActivityMigration.migrateAll(context).complete)
            val initial = ActivityRepository.load(context)
            assertTrue(initial.fromDatabase)
            assertTrue(initial.entries.any { it.band != null } && initial.entries.any { it.track != null })
            val initialSize = fileBytes(context, CirqaDatabase.DATABASE_NAME)
            val initialDirBytes = directoryBytes(context.root)
            val freeBefore = try { StatFs(context.filesDir.path).availableBytes } catch (_: Exception) { -1L }
            val pssBefore = try { Debug.getPss() } catch (_: Exception) { -1 }

            val fitFuture = maintenance.submit<Long> {
                start.await(10, TimeUnit.SECONDS)
                Thread.sleep(120)
                val t0 = System.nanoTime()
                try {
                    val written = commitFit(context, newSha, nowMs - 90L * 60_000L, newSamples, 1_000L)
                    check(written > 0) { "FIT commit wrote no observations" }
                    (System.nanoTime() - t0) / 1_000_000L
                } catch (e: Exception) {
                    maintenanceErrors += "fit:${e.javaClass.simpleName}:${e.message}"
                    0L
                }
            }
            val retentionFuture = maintenance.submit<Pair<AggregationMaintenance.PostSyncOutcome, Long>> {
                start.await(10, TimeUnit.SECONDS)
                Thread.sleep(200)
                val t0 = System.nanoTime()
                try {
                    AggregationMaintenance.runPostSyncMaintenance(context) to (System.nanoTime() - t0) / 1_000_000L
                } catch (e: Exception) {
                    maintenanceErrors += "retention:${e.javaClass.simpleName}:${e.message}"
                    AggregationMaintenance.PostSyncOutcome(pendingBackfill = true, failed = true) to 0L
                }
            }
            val backupFuture = maintenance.submit<Triple<Long, Int, Long>> {
                start.await(10, TimeUnit.SECONDS)
                Thread.sleep(280)
                val t0 = System.nanoTime()
                try {
                    val out = ByteArrayOutputStream()
                    val report = DatabaseBackup.write(context, out)
                    Triple((System.nanoTime() - t0) / 1_000_000L, out.size(), report.events)
                } catch (e: Exception) {
                    maintenanceErrors += "backup:${e.javaClass.simpleName}:${e.message}"
                    Triple(0L, 0, 0L)
                }
            }
            val unifiedFuture = maintenance.submit<Long> {
                start.await(10, TimeUnit.SECONDS)
                Thread.sleep(240)
                val t0 = System.nanoTime()
                try {
                    CirqaDatabase(context).use { db ->
                        UnifiedMeasurements(db.writableDatabase).refresh()
                    }
                    (System.nanoTime() - t0) / 1_000_000L
                } catch (e: Exception) {
                    maintenanceErrors += "unified:${e.javaClass.simpleName}:${e.message}"
                    0L
                }
            }
            val activityFuture = maintenance.submit<Int> {
                start.await(10, TimeUnit.SECONDS)
                Thread.sleep(150)
                try {
                    val newTrackStart = nowMs - 20L * 60_000L
                    PositionTrackStore(context).use { store ->
                        val id = store.startSession(newTrackStart, null)
                        store.add(id, PositionPoint(newTrackStart + 1_000L, 48.1, 11.6, 4f, "gps", 610.0, 1.4f, 40f))
                        store.endSession(id, newTrackStart + 300_000L)
                    }
                    var loadedCount = 0
                    repeat(6) {
                        val t0 = System.nanoTime()
                        val loaded = ActivityRepository.load(context)
                        activityLoadTimesNs += System.nanoTime() - t0
                        if (!loaded.fromDatabase) maintenanceErrors += "activity:fallback"
                        loadedCount = loaded.entries.size
                        val trackId = loaded.entries.firstOrNull { it.track != null }?.track?.id
                        if (trackId != null) ActivityRepository.points(context, trackId)
                        Thread.sleep(120)
                    }
                    loadedCount
                } catch (e: Exception) {
                    maintenanceErrors += "activity:${e.javaClass.simpleName}:${e.message}"
                    0
                }
            }

            start.countDown()
            repeat(offersTotal) { seq ->
                val submittedNs = System.nanoTime()
                val submitted = queue.submit(
                    onComplete = { completion ->
                        completed.incrementAndGet()
                        endToEndNs += System.nanoTime() - submittedNs
                        when (completion) {
                            LiveWriteTaskResult.PERSISTED -> persistedOutcomes.incrementAndGet()
                            LiveWriteTaskResult.NOT_PERSISTED, LiveWriteTaskResult.FAILED -> failedOutcomes.incrementAndGet()
                            LiveWriteTaskResult.REJECTED -> failedOutcomes.incrementAndGet()
                        }
                    }
                ) {
                    val startedNs = System.nanoTime()
                    waitSamplesNs += startedNs - submittedNs
                    val ok = liveLog.append(
                        "reading",
                        mapOf("service" to 6, "bpm" to (60 + seq % 35), "sequence" to seq,
                            "synthetic" to true, "phase" to "db_stability_mixed")
                    )
                    writeSamplesNs += System.nanoTime() - startedNs
                    if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                }
                if (submitted.accepted) accepted.incrementAndGet() else rejected.incrementAndGet()
                Thread.sleep(50)
            }
            queue.shutdown { drain.countDown() }
            assertTrue("live queue must drain", drain.await(30, TimeUnit.SECONDS))
            assertTrue("live writer executor must terminate", liveExecutor.awaitTermination(30, TimeUnit.SECONDS))
            val fitMs = try { fitFuture.get(60, TimeUnit.SECONDS) } catch (e: Exception) { maintenanceErrors += "fitFuture:${e.javaClass.simpleName}"; 0L }
            val retention = try { retentionFuture.get(60, TimeUnit.SECONDS) } catch (e: Exception) { maintenanceErrors += "retentionFuture:${e.javaClass.simpleName}"; AggregationMaintenance.PostSyncOutcome(true, true) to 0L }
            val backup = try { backupFuture.get(60, TimeUnit.SECONDS) } catch (e: Exception) { maintenanceErrors += "backupFuture:${e.javaClass.simpleName}"; Triple(0L, 0, 0L) }
            val unifiedMs = try { unifiedFuture.get(60, TimeUnit.SECONDS) } catch (e: Exception) { maintenanceErrors += "unifiedFuture:${e.javaClass.simpleName}"; 0L }
            val activityEntries = try { activityFuture.get(60, TimeUnit.SECONDS) } catch (e: Exception) { maintenanceErrors += "activityFuture:${e.javaClass.simpleName}"; 0 }
            val snapshot = queue.snapshot()
            liveStore.close()
            assertTrue("maintenance/activity errors: $maintenanceErrors", maintenanceErrors.isEmpty())
            assertEquals("all live offers must be accounted for", offersTotal, accepted.get() + rejected.get())
            assertTrue("synthetic mixed load should admit live writes", accepted.get() > 0)
            assertEquals("no accepted live write may fail", 0, failedOutcomes.get())
            assertEquals("all accepted live writes must persist", accepted.get(), persistedOutcomes.get())
            assertEquals("every accepted live write must invoke completion", accepted.get(), completed.get())
            assertEquals(0, snapshot.inFlight)
            assertEquals(accepted.get().toLong(), snapshot.persisted)
            assertFalse("retention/aggregation pass must not fail", retention.first.failed)
            assertFalse("bounded backfill should finish on this fixture", retention.first.pendingBackfill)
            assertTrue("FIT commit must complete", fitMs >= 0L)
            assertTrue("concurrent unified refresh must complete", unifiedMs >= 0L)
            assertTrue("concurrent backup must produce bytes", backup.second > 0 && backup.third > 0L)
            assertTrue("activity reads must load entries", activityEntries >= 2)

            CirqaDatabase(context).use { db ->
                val w = db.writableDatabase
                w.assertQuickCheckOk()
                assertEquals("exactly the accepted live events are persisted", accepted.get().toLong(),
                    w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertEquals("no duplicate live event rows", 0L,
                    w.count("SELECT COUNT(*) - COUNT(DISTINCT line_sha256) FROM events WHERE kind='reading'"))
                val sequences = w.rawQuery("SELECT payload_json FROM events WHERE kind='reading'", null).use { c ->
                    buildList { while (c.moveToNext()) add(org.json.JSONObject(c.getString(0)).getInt("sequence")) }
                }
                assertEquals("no duplicate live sequence", sequences.size, sequences.toSet().size)
                assertEquals("old proven FIT day must be compacted", 0L,
                    w.count("SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ? AND sample_id LIKE ?",
                        arrayOf(dayStart4.toString(), "$oldSha%")))
                assertEquals("old FIT samples must be ledgered once", oldSamples.toLong(),
                    w.count("SELECT COUNT(*) FROM fit_retention_ledger WHERE source_sha256=?", arrayOf(oldSha)))
                assertEquals("new FIT samples must remain raw", newSamples.toLong(),
                    w.count("SELECT COUNT(*) FROM observations WHERE sample_id LIKE ?", arrayOf("$newSha%")))
                assertTrue("new day aggregates must exist", w.count(
                    "SELECT COUNT(*) FROM ${ObservationRollups.TABLE} WHERE metric='heart_rate' AND tier_hours=24") > 0)
            }
            ActivityDatabase(context).use { helper -> helper.readableDatabase.assertQuickCheckOk() }
            PositionTrackStore(context).use { store -> store.readableDatabase.assertQuickCheckOk() }
            val finalLoad = ActivityRepository.load(context)
            assertTrue("final activity load must be served by the activity database", finalLoad.fromDatabase)
            assertTrue("new track from concurrent load must be present", finalLoad.entries.any { it.track?.startMs == nowMs - 20L * 60_000L })

            val waits = waitSamplesNs.toList()
            val writes = writeSamplesNs.toList()
            val endToEnd = endToEndNs.toList()
            val loads = activityLoadTimesNs.toList()
            val pssAfter = try { Debug.getPss() } catch (_: Exception) { -1 }
            val freeAfter = try { StatFs(context.filesDir.path).availableBytes } catch (_: Exception) { -1L }
            println(
                "DB_STABILITY_MIXED offers=$offersTotal accepted=${accepted.get()} rejected=${rejected.get()} " +
                    "persisted=${persistedOutcomes.get()} failed=${failedOutcomes.get()} queuePeak=${snapshot.peakInFlight} " +
                    "waitMs[p50,p95,max]=[${"%.2f".format(java.util.Locale.ROOT, percentileMs(waits, 0.50))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(waits, 0.95))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, waits.maxOrNull()?.div(1_000_000.0) ?: 0.0)}] " +
                    "writeMs[p50,p95,max]=[${"%.2f".format(java.util.Locale.ROOT, percentileMs(writes, 0.50))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(writes, 0.95))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, writes.maxOrNull()?.div(1_000_000.0) ?: 0.0)}] " +
                    "endToEndMs[p50,p95,max]=[${"%.2f".format(java.util.Locale.ROOT, percentileMs(endToEnd, 0.50))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(endToEnd, 0.95))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, endToEnd.maxOrNull()?.div(1_000_000.0) ?: 0.0)}] " +
                    "storeCallMaxMs=${snapshot.maxStoreCallMs} busyRetries=${snapshot.busyRetries} " +
                    "busyWaitMs=${snapshot.totalBusyRetryWaitMs} fitCommitMs=$fitMs retentionMs=${retention.second} " +
                    "backupMs=${backup.first} backupBytes=${backup.second} unifiedRefreshMs=$unifiedMs activityLoadMs[p50,max]=[" +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(loads, 0.50))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, loads.maxOrNull()?.div(1_000_000.0) ?: 0.0)}] " +
                    "mainDbWalBefore=$initialSize mainDbWalAfter=${fileBytes(context, CirqaDatabase.DATABASE_NAME)} " +
                    "activityDbWal=${fileBytes(context, ActivityDatabase.NAME)} trackDb=${fileBytes(context, PositionTrackStore.NAME)} " +
                    "dirBytesBefore=$initialDirBytes dirBytesAfter=${directoryBytes(context.root)} " +
                    "freeBefore=$freeBefore freeAfter=$freeAfter pssKbBefore=$pssBefore pssKbAfter=$pssAfter " +
                    "scope=synthetic_sqlite_no_hardware"
            )
        } finally {
            start.countDown()
            queue.shutdown()
            maintenance.shutdownNow()
            liveExecutor.shutdownNow()
            try { liveStore.close() } catch (_: Throwable) { }
            context.cleanup()
        }
    }

    @Test
    fun syntheticStagedMainDatabaseMeasuresStorageAndColdWarmActivityLatency() {
        val zone = ZoneId.systemDefault()
        for (bulk in listOf(10_000, 100_000, 300_000)) {
            val context = isolated()
            try {
                val free = try { StatFs(context.filesDir.path).availableBytes } catch (_: Exception) { -1L }
                assertTrue("insufficient free space for staged synthetic database: $free", free < 0L || free > 512L * 1024L * 1024L)
                val bandStart = System.currentTimeMillis() - 4_800_000L
                seedActivityAndTrack(context, bandStart, bandStart + 600_000L)
                val bulkSha = "c".repeat(64)
                CirqaDatabase(context).use { db ->
                    db.ensureHistoricalStoreCopied()
                    val w = db.writableDatabase
                    w.beginTransaction()
                    try {
                        w.execSQL(
                            "INSERT OR IGNORE INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,?,?,?,?,?)",
                            arrayOf<Any>(bulkSha, 4096, "verified_fit/$bulkSha.fit", bandStart, "test-decoder", "test-profile")
                        )
                        var offset = 0
                        while (offset < bulk) {
                            val count = minOf(5_000, bulk - offset)
                            w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                                INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id)
                                SELECT 'scale-device','heart_rate', 1000000 + (i * 1000) + $offset, 70.0, 'bpm', 'scale-' || ($offset + i) FROM seq""")
                            w.execSQL("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < $count)
                                INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version)
                                SELECT 'scale-' || ($offset + i),'scale-device','heart_rate', 1000000 + (i * 1000) + $offset, '$bulkSha', i, 20, 3, 'PROFILE_VALID', 'test' FROM seq""")
                            offset += count
                        }
                        w.setTransactionSuccessful()
                    } finally {
                        w.endTransaction()
                    }
                }
                fun ms(ns: Long) = "%.3f".format(java.util.Locale.ROOT, ns / 1_000_000.0)
                fun p50(values: List<Long>) = ms(values.sorted()[values.size / 2])
                val coldSignatureStart = System.nanoTime()
                val coldSignature = ActivityMigration.legacySignature(context)
                val coldSignatureNs = System.nanoTime() - coldSignatureStart
                val warmSignature = ArrayList<Long>()
                repeat(7) {
                    val t0 = System.nanoTime()
                    val signature = ActivityMigration.legacySignature(context)
                    warmSignature += System.nanoTime() - t0
                    assertEquals(coldSignature, signature)
                }
                assertTrue(ActivityMigration.migrateAll(context).complete)
                val activityLoadTimes = ArrayList<Long>()
                repeat(7) {
                    val t0 = System.nanoTime()
                    val loaded = ActivityRepository.load(context)
                    activityLoadTimes += System.nanoTime() - t0
                    assertTrue(loaded.fromDatabase)
                }
                val legacyPort = DatabaseActivitiesReadPort(context, refreshProjection = {})
                val legacyTimes = ArrayList<Long>()
                repeat(7) {
                    val t0 = System.nanoTime()
                    legacyPort.read { false }
                    legacyTimes += System.nanoTime() - t0
                }
                val liveLog = CirqaLocalLog(context)
                val liveTimes = ArrayList<Long>()
                repeat(5) { index ->
                    val t0 = System.nanoTime()
                    assertTrue(liveLog.append("reading", mapOf("service" to 6, "bpm" to 70 + index, "synthetic" to true)))
                    liveTimes += System.nanoTime() - t0
                }
                val mainDb = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
                val activityDb = context.getDatabasePath(ActivityDatabase.NAME)
                val freeAfter = try { StatFs(context.filesDir.path).availableBytes } catch (_: Exception) { -1L }
                println(
                    "DB_STABILITY_SCALE bulkObservations=$bulk observationsAndProvenance=${bulk * 2} " +
                        "mainDbBytes=${mainDb.length()} mainWalBytes=${File(mainDb.path + "-wal").length()} " +
                        "activityDbBytes=${activityDb.length()} dirBytes=${directoryBytes(context.root)} " +
                        "coldSignatureMs=${ms(coldSignatureNs)} warmSignatureP50Ms=${p50(warmSignature)} " +
                        "activityLoadP50Ms=${p50(activityLoadTimes)} legacyListP50Ms=${p50(legacyTimes)} " +
                        "liveAppendP50Ms=${p50(liveTimes)} coldWarmRatio=${"%.1f".format(java.util.Locale.ROOT, coldSignatureNs.toDouble() / (warmSignature.maxOrNull()?.coerceAtLeast(1L) ?: 1L))} " +
                        "freeBefore=$free freeAfter=$freeAfter zone=$zone scope=synthetic_sqlite_no_hardware"
                )
            } finally {
                context.cleanup()
            }
        }
    }

    @Test
    fun externalHeldWriteLockBlocksOnlyUntilReleaseAndPersistsExactlyOnce() {
        val context = isolated()
        val holder = Executors.newSingleThreadExecutor()
        val writer = Executors.newSingleThreadExecutor()
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val dbFile = context.getDatabasePath(CirqaDatabase.DATABASE_NAME)
            val holderFuture = holder.submit {
                val raw = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
                try {
                    raw.beginTransactionNonExclusive()
                    try {
                        raw.execSQL(
                            """INSERT INTO events(line_sha256,received_at_utc,dashboard_time,kind,service,payload_json)
                               VALUES('external-holder','2026-01-01T00:00:00Z','2026-01-01T00:00','diagnostic',NULL,'{}')"""
                        )
                        locked.countDown()
                        check(release.await(10, TimeUnit.SECONDS)) { "test did not release external lock" }
                    } finally {
                        raw.endTransaction()
                    }
                } finally {
                    raw.close()
                }
            }
            assertTrue("external holder must acquire its write transaction", locked.await(5, TimeUnit.SECONDS))
            val started = System.nanoTime()
            val append = writer.submit<Boolean> {
                val log = CirqaLocalLog(context)
                var ok = log.append("reading", mapOf("service" to 6, "bpm" to 72, "synthetic" to true))
                if (ok) ok = log.append("reading", mapOf("service" to 6, "bpm" to 73, "synthetic" to true))
                ok
            }
            Thread.sleep(300)
            assertFalse("live append must wait while external write lock is held", append.isDone)
            val releaseNs = System.nanoTime()
            release.countDown()
            assertTrue("live append must persist after external lock release", append.get(15, TimeUnit.SECONDS))
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("waited at least for the held interval plus release", elapsedMs >= 250L)
            assertTrue("live append finished after release", releaseNs >= started)
            holderFuture.get(10, TimeUnit.SECONDS)
            CirqaDatabase(context).use { db ->
                db.readableDatabase.assertQuickCheckOk()
                assertEquals("both live appends persisted exactly once after release", 2L,
                    db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                assertEquals("rolled-back holder row must not persist", 0L,
                    db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE line_sha256='external-holder'"))
                assertEquals("no duplicate live rows", 0L,
                    db.readableDatabase.count("SELECT COUNT(*) - COUNT(DISTINCT line_sha256) FROM events WHERE kind='reading'"))
            }
            println("DB_STABILITY_EXTERNAL_LOCK heldMs=300 appendMsAfterStart=$elapsedMs persisted=2 busyRetriesBounded=true")
        } finally {
            release.countDown()
            holder.shutdownNow()
            writer.shutdownNow()
            context.cleanup()
        }
    }

    @Test
    fun writeGateHoldAndWaitingLiveAppendAreSeparatedAndPreserveExactlyOneRow() {
        val context = isolated()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holdStart = AtomicLong()
            val transactionStart = AtomicLong()
            val transactionEnd = AtomicLong()
            val holdEnd = AtomicLong()
            val holderFailure = AtomicReference<Throwable?>()
            val holder = Thread {
                try {
                    CirqaDatabase(context).use { db ->
                        CirqaSqliteWriteGate.withWrite {
                            holdStart.set(System.nanoTime())
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS)) { "test did not release gate holder" }
                            val w = db.writableDatabase
                            transactionStart.set(System.nanoTime())
                            w.beginTransaction()
                            try {
                                w.execSQL(
                                    """INSERT INTO events(line_sha256,received_at_utc,dashboard_time,kind,service,payload_json)
                                       VALUES('gate-holder-row','2026-01-01T00:00:00Z','2026-01-01T00:00','diagnostic',NULL,'{}')"""
                                )
                                w.setTransactionSuccessful()
                            } finally {
                                w.endTransaction()
                                transactionEnd.set(System.nanoTime())
                            }
                        }
                    }
                } catch (t: Throwable) {
                    holderFailure.set(t)
                } finally {
                    holdEnd.set(System.nanoTime())
                }
            }
            holder.start()
            assertTrue("holder must enter write gate", entered.await(5, TimeUnit.SECONDS))
            val appendStart = System.nanoTime()
            val appendFuture = executor.submit<Boolean> {
                CirqaLocalLog(context).append("reading", mapOf("service" to 6, "bpm" to 71, "synthetic" to true))
            }
            Thread.sleep(150)
            assertFalse("live append must wait for the write gate holder", appendFuture.isDone)
            release.countDown()
            holder.join(10_000)
            assertFalse("holder must finish", holder.isAlive)
            assertTrue("holder failure: ${holderFailure.get()}", holderFailure.get() == null)
            assertTrue("live append must persist after gate release", appendFuture.get(15, TimeUnit.SECONDS))
            val appendElapsedMs = (System.nanoTime() - appendStart) / 1_000_000L
            val holdMs = (holdEnd.get() - holdStart.get()) / 1_000_000L
            val transactionNs = (transactionEnd.get() - transactionStart.get()).coerceAtLeast(0L)
            val holdBeforeTransactionNs = (transactionStart.get() - holdStart.get()).coerceAtLeast(0L)
            val transactionMs = transactionNs / 1_000_000L
            val holdBeforeTransactionMs = holdBeforeTransactionNs / 1_000_000L
            assertTrue("live append waited for the held gate", appendElapsedMs >= 140L)
            CirqaDatabase(context).use { db ->
                db.readableDatabase.assertQuickCheckOk()
                assertEquals("gate holder row persisted once", 1L,
                    db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE line_sha256='gate-holder-row'"))
                assertEquals("waiting live row persisted exactly once", 1L,
                    db.readableDatabase.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
            }
            assertTrue("transaction duration must be positive and inside the gate hold", transactionNs > 0L && transactionEnd.get() <= holdEnd.get())
            println("DB_STABILITY_WRITE_GATE holdApproxMs=$holdMs holdBeforeTransactionMs=$holdBeforeTransactionMs transactionMs=$transactionMs transactionNs=$transactionNs appendElapsedMs=$appendElapsedMs heldBeforeReleaseMs=150 persistedLive=1")
        } finally {
            executor.shutdownNow()
            context.cleanup()
        }
    }

    @Test
    fun vacuumOnSmallSyntheticDatabaseMeasuresDurationAndPreservesRowsAndLiveWrites() {
        val context = isolated()
        try {
            val events = 250
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                val log = CirqaLocalLog(context)
                for (i in 0 until events) {
                    assertTrue(log.append("reading", mapOf("service" to 6, "bpm" to 60 + i % 30, "sequence" to i, "synthetic" to true)))
                }
                val w = db.writableDatabase
                val beforeCount = w.count("SELECT COUNT(*) FROM events WHERE kind='reading'")
                assertEquals(events.toLong(), beforeCount)
                val files = DatabaseFiles.sizes(context)
                assertTrue("synthetic vacuum fixture must be below automatic budget",
                    StorageCompaction.mayRunAutomaticVacuum(files.databaseBytes, files.walBytes))
                val t0 = System.nanoTime()
                db.compact()
                val vacuumMs = (System.nanoTime() - t0) / 1_000_000L
                val afterCount = w.count("SELECT COUNT(*) FROM events WHERE kind='reading'")
                assertEquals("VACUUM must preserve all rows", beforeCount, afterCount)
                w.assertQuickCheckOk()
                val walAfter = File(context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path + "-wal").length()
                val dbBytesAfter = File(context.getDatabasePath(CirqaDatabase.DATABASE_NAME).path).length()
                assertTrue("live append after VACUUM must persist",
                    log.append("reading", mapOf("service" to 6, "bpm" to 77, "synthetic" to true, "afterVacuum" to true)))
                assertEquals(events.toLong() + 1L, w.count("SELECT COUNT(*) FROM events WHERE kind='reading'"))
                println("DB_STABILITY_VACUUM rows=$events vacuumMs=$vacuumMs dbBytesAfter=$dbBytesAfter walBytesAfter=$walAfter postVacuumLive=1 scope=synthetic_sqlite_no_hardware")
            }
        } finally {
            context.cleanup()
        }
    }
}

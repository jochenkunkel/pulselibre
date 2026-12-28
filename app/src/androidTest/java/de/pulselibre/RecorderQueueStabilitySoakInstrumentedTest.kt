package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.gamification.GamificationController
import de.pulselibre.gamification.GamificationOutcome
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Synthetic-only API-35 recorder endurance checks. The 30-minute test is deliberately opt-in because it is a
 * separate acceptance run, not part of the 40-minute default FULL CI budget. All database and preferences live under
 * an isolated per-test root. The low baseline is one decoded measurement callback per second, cycling through the
 * nine production-decoded CIRQA services; the production path converts one callback to one queued writeReading task.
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

    @Test
    fun thirtyMinuteOneHertzSyntheticRecorderSoakWithParallelProductReadsAndMaintenance() {
        val arguments = InstrumentationRegistry.getArguments()
        val enabled = arguments.getString("runRecorderThirtyMinuteSoak") == "true"
        assumeTrue("manual soak acceptance run requires -e runRecorderThirtyMinuteSoak true", enabled)
        val durationMinutes = arguments.getString("recorderSoakDurationMinutes")?.toLongOrNull() ?: 30L
        require(durationMinutes in 30L..60L) { "recorderSoakDurationMinutes must be between 30 and 60" }

        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "recorder-${durationMinutes}m-soak-").toFile()
        val context = IsolatedContext(base, root, "recorder-soak-${System.nanoTime()}")
        val store = CirqaDatabaseEventLineStore(context)
        val log = CirqaLocalLog(store)
        val writer = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = writer, capacity = 64)
        val readers = Executors.newScheduledThreadPool(2)
        val accepted = AtomicInteger()
        val rejected = AtomicInteger()
        val completed = AtomicInteger()
        val persisted = AtomicInteger()
        val failures = AtomicInteger()
        val streakReads = AtomicInteger()
        val activityReads = AtomicInteger()
        val trendReads = AtomicInteger()
        val maintenanceRuns = AtomicInteger()
        val backupRuns = AtomicInteger()
        val backupBytes = AtomicLong()
        val compactions = AtomicInteger()
        val readErrors = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val maintenanceErrors = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val maxAgeMs = AtomicLong()
        val maxActiveWriterMs = AtomicLong()
        val maxActiveCallbackMs = AtomicLong()
        val maxPssKb = AtomicLong()
        val maxJavaHeapBytes = AtomicLong()
        val controller = GamificationController(context)
        val zone = ZoneId.systemDefault()
        val uiHistoryFrom = LocalDate.now(zone).minusDays(14)

        log.onAppendMetrics = { metrics ->
            queue.recordStoreMetrics(metrics.sqliteCallNs, metrics.busyRetryWaitNs, metrics.busyRetries)
        }
        val uiTask = readers.scheduleAtFixedRate({
            try {
                when (controller.loadDashboard()) {
                    is GamificationOutcome.Success -> streakReads.incrementAndGet()
                    is GamificationOutcome.Error -> readErrors.add("streak_dashboard_error")
                }
            } catch (failure: Throwable) {
                readErrors.add("streak_${failure.javaClass.simpleName}")
            }
        }, 1, 5, TimeUnit.SECONDS)
        val activityAndTrendTask = readers.scheduleAtFixedRate({
            try {
                DatabaseActivitiesReadPort(context).read { false }
                activityReads.incrementAndGet()
                val now = Instant.ofEpochMilli(System.currentTimeMillis())
                val start = uiHistoryFrom.atStartOfDay(zone).toInstant()
                val weekStart = LocalDate.now(zone).minusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()
                val weekEnd = LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                DatabaseTrendCardReadPort(context).read(
                    TrendCardReadRequest(
                        historyStart = start,
                        completeDaysEnd = now,
                        stepsWithTodayEnd = now,
                        bandWeekStartMs = weekStart,
                        bandWeekEndMs = weekEnd,
                    ),
                )
                trendReads.incrementAndGet()
            } catch (failure: Throwable) {
                readErrors.add("activity_trend_${failure.javaClass.simpleName}")
            }
        }, 10, 30, TimeUnit.SECONDS)
        val backupTask = readers.scheduleAtFixedRate({
            try {
                val archive = ByteArrayOutputStream()
                DatabaseBackup.write(context, archive)
                backupBytes.addAndGet(archive.size().toLong())
                backupRuns.incrementAndGet()
                maintenanceRuns.incrementAndGet()
            } catch (failure: Throwable) {
                maintenanceErrors.add("backup_${failure.javaClass.simpleName}")
            }
        }, 5, 5, TimeUnit.MINUTES)
        val compactionTask = readers.scheduleAtFixedRate({
            try {
                val ran = StorageCompaction.compactOrDefer {
                    CirqaDatabase(context).use { it.writableDatabase.execSQL("VACUUM") }
                }
                if (ran) compactions.incrementAndGet()
                maintenanceRuns.incrementAndGet()
            } catch (failure: Throwable) {
                maintenanceErrors.add("vacuum_${failure.javaClass.simpleName}")
            }
        }, 10, 10, TimeUnit.MINUTES)

        val durationMs = TimeUnit.MINUTES.toMillis(durationMinutes)
        val startedAt = SystemClock.elapsedRealtime()
        val elapsedSamples = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        try {
            CirqaDatabase(context).use { assertEquals(0L, it.eventCount()) }
            var sequence = 0
            while (SystemClock.elapsedRealtime() - startedAt < durationMs) {
                val targetAt = startedAt + sequence * 1_000L
                while (SystemClock.elapsedRealtime() < targetAt) {
                    SystemClock.sleep((targetAt - SystemClock.elapsedRealtime()).coerceAtMost(25L))
                }
                val submittedAt = System.nanoTime()
                val submittedSequence = sequence
                val (service, fields) = syntheticReading(submittedSequence)
                val result = queue.submit(onComplete = { outcome ->
                    completed.incrementAndGet()
                    if (outcome == LiveWriteTaskResult.PERSISTED) persisted.incrementAndGet()
                    else failures.incrementAndGet()
                }) {
                    queue.beginStoreCall()
                    try {
                        if (log.append("reading", fields + mapOf(
                                "service" to service,
                                "sequence" to submittedSequence,
                                "synthetic" to true,
                                "soak_profile" to "one_hz_cycling_nine_services",
                            ))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                    } finally {
                        queue.endStoreCall()
                    }
                }
                if (result.accepted) accepted.incrementAndGet() else rejected.incrementAndGet()
                elapsedSamples.add(System.nanoTime() - submittedAt)
                sequence++

                val snapshot = queue.snapshot()
                maxAgeMs.accumulateAndGet(maxOf(snapshot.oldestAgeMs ?: 0L, snapshot.activeTaskAgeMs ?: 0L)) { a, b -> maxOf(a, b) }
                maxActiveWriterMs.accumulateAndGet(
                    maxOf(
                        snapshot.maxExecutionMs,
                        if (snapshot.phase == BoundedLiveWriteQueue.ProcessingPhase.WRITER) snapshot.activePhaseMs ?: 0L else 0L,
                    ),
                ) { a, b -> maxOf(a, b) }
                maxActiveCallbackMs.accumulateAndGet(
                    maxOf(snapshot.maxCallbackMs, snapshot.activeCallbackMs ?: 0L),
                ) { a, b -> maxOf(a, b) }
                if (sequence % 60 == 0) {
                    maxPssKb.accumulateAndGet(Debug.getPss()) { a, b -> maxOf(a, b) }
                    val runtime = Runtime.getRuntime()
                    val used = runtime.totalMemory() - runtime.freeMemory()
                    maxJavaHeapBytes.accumulateAndGet(used) { a, b -> maxOf(a, b) }
                }
            }
            val deadline = startedAt + durationMs
            while (SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep((deadline - SystemClock.elapsedRealtime()).coerceAtMost(100L))
            }
            uiTask.cancel(false)
            activityAndTrendTask.cancel(false)
            backupTask.cancel(false)
            compactionTask.cancel(false)
            readers.shutdown()
            assertTrue("UI/streak and maintenance readers must finish", readers.awaitTermination(90, TimeUnit.SECONDS))

            val drained = CountDownLatch(1)
            queue.shutdown { drained.countDown() }
            assertTrue("30-minute accepted queue must drain", drained.await(90, TimeUnit.SECONDS))
            assertTrue(writer.awaitTermination(90, TimeUnit.SECONDS))
            store.close()

            val finalSnapshot = queue.snapshot()
            val rows = CirqaDatabase(context).use { it.allLines() }
            val sequences = rows.map { JSONObject(it).getInt("sequence") }
            val elapsedSeconds = (SystemClock.elapsedRealtime() - startedAt) / 1_000.0
            val measuredRate = sequence / elapsedSeconds
            val p50OfferMs = percentileMs(elapsedSamples.toList(), 0.50)
            val p95OfferMs = percentileMs(elapsedSamples.toList(), 0.95)
            assertTrue("soak must cover at least $durationMinutes minutes", elapsedSeconds >= durationMinutes * 60.0)
            val expectedOffers = durationMinutes * 60L
            assertTrue("one-Hz producer must create at least ${expectedOffers - 5} readings (got $sequence)",
                sequence >= expectedOffers - 5)
            assertEquals(sequence, accepted.get())
            assertEquals("normal baseline must not reject offers", 0, rejected.get())
            assertEquals(accepted.get(), persisted.get())
            assertEquals(accepted.get(), completed.get())
            assertEquals("accepted write failures must remain zero", 0, failures.get())
            assertEquals("independent DB count must equal accepted writes", accepted.get(), rows.size)
            assertEquals("all DB sequence IDs must be unique", rows.size, sequences.toSet().size)
            assertEquals((0 until sequence).toList(), sequences.sorted())
            assertEquals(accepted.get().toLong(), finalSnapshot.persisted)
            assertEquals(0, finalSnapshot.inFlight)
            assertTrue("UI/streak controller must run throughout", streakReads.get() >= durationMinutes * 12 - 10)
            assertTrue("activity read port must run repeatedly", activityReads.get() >= durationMinutes * 2 - 10)
            assertTrue("trend read port must run repeatedly", trendReads.get() >= durationMinutes * 2 - 10)
            assertTrue("periodic backups must run throughout", backupRuns.get() >= durationMinutes / 5 - 1)
            assertTrue("periodic compaction must run throughout", compactions.get() >= durationMinutes / 10 - 1)
            assertTrue("backup output must be non-empty", backupBytes.get() > 0L)
            assertTrue("reader errors: $readErrors", readErrors.isEmpty())
            assertTrue("maintenance errors: $maintenanceErrors", maintenanceErrors.isEmpty())

            println(
                "RECORDER_${durationMinutes}M_SOAK durationMs=${SystemClock.elapsedRealtime() - startedAt} " +
                    "offered=$sequence accepted=${accepted.get()} rejected=${rejected.get()} " +
                    "completed=${completed.get()} persisted=${persisted.get()} failed=${failures.get()} " +
                    "dbRows=${rows.size} duplicates=${rows.size - sequences.toSet().size} " +
                    "rateHz=${"%.4f".format(java.util.Locale.ROOT, measuredRate)} " +
                    "peakQueue=${finalSnapshot.peakInFlight} maxAgeMs=${maxAgeMs.get()} " +
                    "maxWriterMs=${maxActiveWriterMs.get()} maxCallbackMs=${maxActiveCallbackMs.get()} " +
                    "sqliteBusyRetries=${finalSnapshot.busyRetries} busyRetryWaitMs=${finalSnapshot.totalBusyRetryWaitMs} " +
                    "maxPssKb=${maxPssKb.get()} maxJavaHeapBytes=${maxJavaHeapBytes.get()} " +
                    "streakReads=${streakReads.get()} activityReads=${activityReads.get()} trendReads=${trendReads.get()} " +
                    "maintenanceRuns=${maintenanceRuns.get()} backupRuns=${backupRuns.get()} " +
                    "compactions=${compactions.get()} backupBytes=${backupBytes.get()} " +
                    "offerMsP50=$p50OfferMs offerMsP95=$p95OfferMs scope=synthetic_emulator_only",
            )
        } finally {
            uiTask.cancel(true)
            activityAndTrendTask.cancel(true)
            backupTask.cancel(true)
            compactionTask.cancel(true)
            readers.shutdownNow()
            queue.shutdown()
            writer.shutdownNow()
            store.close()
            context.clearPreferences()
            root.deleteRecursively()
        }
    }

    private fun syntheticReading(sequence: Int): Pair<Int, Map<String, Any?>> = when (sequence % 9) {
        0 -> GarminRealtime.HEART_RATE_SERVICE to mapOf("bpm" to 65 + sequence % 30, "resting_bpm" to 55)
        1 -> GarminRealtime.STEPS_SERVICE to mapOf("steps" to sequence.toLong(), "goal" to 8_000L)
        2 -> GarminRealtime.CALORIES_SERVICE to mapOf("total" to sequence.toLong(), "active" to sequence / 2.0)
        3 -> GarminRealtime.INTENSITY_SERVICE to mapOf("moderate" to sequence % 30, "vigorous" to sequence % 8)
        4 -> GarminRealtime.HRV_SERVICE to mapOf("rr_ms" to 850 + sequence % 100)
        5 -> GarminRealtime.STRESS_SERVICE to mapOf("stress" to sequence % 100)
        6 -> GarminRealtime.SPO2_SERVICE to mapOf("spo2_percent" to 95 + sequence % 5)
        7 -> GarminRealtime.BODY_BATTERY_SERVICE to mapOf("body_battery" to 50 + sequence % 50)
        else -> GarminRealtime.RESPIRATION_SERVICE to mapOf("breaths_per_min" to 12 + sequence % 10)
    }

    private fun percentileMs(valuesNs: List<Long>, percentile: Double): Double {
        if (valuesNs.isEmpty()) return 0.0
        val sorted = valuesNs.sorted()
        val index = (kotlin.math.ceil(percentile * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[index] / 1_000_000.0
    }
}

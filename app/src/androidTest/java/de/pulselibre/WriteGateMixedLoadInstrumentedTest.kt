package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableValue
import de.pulselibre.wearable.virtual.VirtualClock
import de.pulselibre.wearable.virtual.VirtualDeviceSpec
import de.pulselibre.wearable.virtual.VirtualObservationSample
import de.pulselibre.wearable.virtual.VirtualWearableAdapter
import de.pulselibre.wearable.virtual.VirtualWearableSession
import de.pulselibre.gamification.DatabaseGamificationReadPort
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

/**
 * Welle 15A Quest 6: long synthetic mixed load (>=10,000 live write offers) with real SQLite bulk transactions
 * (canonical history, FIT, retention, backup) while measuring explicit outcomes, queue bounds and wait/execution
 * percentiles. Isolated synthetic database/prefs only; no hardware, production data, energy or release evidence.
 */
@RunWith(AndroidJUnit4::class)
class WriteGateMixedLoadInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        private val root: File,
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
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val diskName = "${prefix}_$name"
            names += diskName
            return base.getSharedPreferences(diskName, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun clearPrefs() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        }
    }

    private fun percentileMs(valuesNs: List<Long>, percentile: Double): Double {
        if (valuesNs.isEmpty()) return 0.0
        val sorted = valuesNs.sorted()
        val index = Math.ceil(percentile * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[index] / 1_000_000.0
    }

    private fun ms(ns: Long): Double = ns / 1_000_000.0

    private fun zipEntryTexts(archive: ByteArray): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) result[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                zip.closeEntry()
            }
        }
        return result
    }

    private fun historyRecord(
        batch: Int,
        index: Int,
        atMs: Long,
        provenance: GenericObservationProvenance? = null,
    ) = CanonicalObservationRecord(
        deviceId = "mixed-history-device",
        metric = "steps",
        measuredAtEpochMillis = atMs,
        value = 100.0 + index,
        unit = "count",
        sampleId = "mixed-history-$batch-$index",
        receivedAtEpochMillis = atMs + 50L,
        provenance = provenance,
    )

    @Test
    fun mixedLoadWith10000LiveOffersKeepsQueueBoundedAndReportsExplicitOutcomesAndLatencies() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "writegate-mixed-").toFile()
        val context = IsolatedContext(base, root, "writegate-${System.nanoTime()}")
        val offersTotal = 10_000
        val capacity = 64
        val liveStore = CirqaDatabaseEventLineStore(context)
        val liveLog = CirqaLocalLog(liveStore)
        val liveExecutor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = liveExecutor, capacity = capacity)
        val operations = Executors.newFixedThreadPool(4)
        val producers = Executors.newFixedThreadPool(4)
        val bulkPaused = CountDownLatch(1)
        val releaseBulk = CountDownLatch(1)
        val startWorkers = CountDownLatch(1)
        val drainCallback = CountDownLatch(1)
        val hookArmed = AtomicBoolean(true)

        val accepted = AtomicInteger(0)
        val admissionRejected = AtomicInteger(0)
        val persistedOutcomes = AtomicInteger(0)
        val failedOutcomes = AtomicInteger(0)
        val executorRejectedOutcomes = AtomicInteger(0)
        val completedOffers = AtomicInteger(0)
        val waitSamplesNs = ConcurrentLinkedQueue<Long>()
        val executionSamplesNs = ConcurrentLinkedQueue<Long>()
        val endToEndSamplesNs = ConcurrentLinkedQueue<Long>()
        val fullQueueObserved = AtomicBoolean(false)
        val produceErrors = CopyOnWriteArrayList<Throwable>()

        val now = System.currentTimeMillis()
        val oldSleepAt = now - 10L * 86_400_000L
        val oldSleep = (0 until 40).map { index ->
            CanonicalObservationRecord(
                deviceId = "mixed-sleep-device",
                metric = "sleep_level",
                measuredAtEpochMillis = oldSleepAt + index * 1_000L,
                value = 2.0,
                unit = "profile_code",
                sampleId = "mixed-old-sleep-$index",
                receivedAtEpochMillis = oldSleepAt + index * 1_000L + 10L,
                provenance = null,
            )
        }
        val historyProv = GenericObservationProvenance(
            vendor = "mixed-vendor",
            protocol = "mixed-protocol",
            decoderVersion = "mixed-decoder",
            sourceKind = GenericObservationSourceKind.HISTORY,
            qualityCode = "UNATTESTED",
            timeBasis = "DEVICE_CLOCK",
            schemaVersion = 1,
        )
        val fitSha = "b".repeat(64)
        val fitRows = 250
        val fitObservations = (0 until fitRows).map { index ->
            FitHistoricalObservations.Observation(
                metric = FitHistoricalObservations.Metric.HEART_RATE,
                timestampEpochMillis = now - 3600_000L + index * 1_000L,
                value = 65.0 + (index % 20),
                unit = FitHistoricalObservations.Metric.HEART_RATE.unit,
                sourceFileSha256 = fitSha,
                recordOrdinal = index + 1,
                globalMessageNumber = 20,
                fieldNumber = 3,
                quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                idempotencyKey = "mixed-fit-$index",
                duplicateFingerprint = "mixed-fit-fingerprint-$index",
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
            )
        }

        var historyPersisted = 0
        var historyDuplicates = 0
        var fitCommitted = 0
        var retentionRemoved = 0L
        var backupEvents = 0L
        var backupBytes = 0
        var backupMs = 0.0

        try {
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
            }
            // Seed old synthetic sleep rows for the concurrent retention pass.
            val seedReport = DatabaseCanonicalObservationStore(context).use { it.appendAtomic(oldSleep) }
            assertTrue("seed old sleep rows must be committed", seedReport.committed)
            assertEquals(oldSleep.size, seedReport.persistedCount)

            val historyFuture = operations.submit<IntArray> {
                val store = DatabaseCanonicalObservationStore(context)
                DatabaseCanonicalObservationStore.beforeCommitForTest = {
                    if (hookArmed.compareAndSet(true, false)) {
                        bulkPaused.countDown()
                        check(releaseBulk.await(20, TimeUnit.SECONDS)) { "test did not release held bulk transaction" }
                    }
                }
                var committedTotal = 0
                var duplicateTotal = 0
                try {
                    val batch0 = (0 until 300).map { index ->
                        historyRecord(0, index, now + index * 1_000L, if (index % 2 == 0) historyProv else null)
                    }
                    val first = store.appendAtomic(batch0)
                    assertTrue("held long canonical history transaction must commit", first.committed)
                    committedTotal += first.persistedCount
                    duplicateTotal += first.identicalDuplicateCount

                    Thread.sleep(100)
                    val batch1 = (0 until 100).map { index ->
                        historyRecord(1, index, now + 500_000L + index * 1_000L)
                    }
                    // Include an exact duplicate in the batch to exercise idempotent duplicates during mixed load.
                    val second = store.appendAtomic(batch1 + batch1[0])
                    assertTrue("second canonical history transaction must commit", second.committed)
                    committedTotal += second.persistedCount
                    duplicateTotal += second.identicalDuplicateCount
                    assertTrue((first.persistedCount + second.persistedCount) == 400)
                    assertTrue(second.identicalDuplicateCount == 1)
                } finally {
                    DatabaseCanonicalObservationStore.beforeCommitForTest = null
                    store.close()
                }
                intArrayOf(committedTotal, duplicateTotal)
            }

            assertTrue("long bulk canonical history transaction must reach its held commit boundary",
                bulkPaused.await(15, TimeUnit.SECONDS))

            // Submissions are paced so thousands of offers overlap the long bulk lock and later writer drain.
            val effectiveCapacity = capacity
            val futures = (0 until 4).map { producerIndex ->
                producers.submit {
                    try {
                        startWorkers.await(15, TimeUnit.SECONDS)
                        val start = producerIndex
                        for (sequence in start until offersTotal step 4) {
                            val submittedNs = System.nanoTime()
                            val result = queue.submit(
                                onComplete = { completion ->
                                    completedOffers.incrementAndGet()
                                    endToEndSamplesNs.add(System.nanoTime() - submittedNs)
                                    when (completion) {
                                        LiveWriteTaskResult.PERSISTED -> persistedOutcomes.incrementAndGet()
                                        LiveWriteTaskResult.NOT_PERSISTED,
                                        LiveWriteTaskResult.FAILED -> failedOutcomes.incrementAndGet()
                                        LiveWriteTaskResult.REJECTED -> executorRejectedOutcomes.incrementAndGet()
                                    }
                                }
                            ) {
                                val startedNs = System.nanoTime()
                                waitSamplesNs.add(startedNs - submittedNs)
                                val outcome = if (liveLog.append(
                                    "reading",
                                    mapOf(
                                        "service" to 6,
                                        "bpm" to (60 + sequence % 40),
                                        "sequence" to sequence,
                                        "synthetic" to true,
                                        "phase" to "mixed_15a",
                                    )
                                )) {
                                    LiveWriteOutcome.PERSISTED
                                } else {
                                    LiveWriteOutcome.NOT_PERSISTED
                                }
                                executionSamplesNs.add(System.nanoTime() - startedNs)
                                outcome
                            }
                            if (result.accepted) accepted.incrementAndGet() else admissionRejected.incrementAndGet()
                            if (queue.snapshot().inFlight == effectiveCapacity) fullQueueObserved.set(true)
                            Thread.sleep(1)
                        }
                    } catch (failure: Throwable) {
                        produceErrors += failure
                        throw failure
                    }
                }
            }

            val backupFuture = operations.submit<Triple<Long, Int, Long>> {
                startWorkers.await(15, TimeUnit.SECONDS)
                releaseBulk.await(15, TimeUnit.SECONDS)
                Thread.sleep(80)
                val startedNs = System.nanoTime()
                val archive = ByteArrayOutputStream()
                val report = DatabaseBackup.write(context, archive)
                Triple(System.nanoTime() - startedNs, archive.size(), report.events)
            }
            val retentionFuture = operations.submit<Long> {
                startWorkers.await(15, TimeUnit.SECONDS)
                releaseBulk.await(15, TimeUnit.SECONDS)
                Thread.sleep(120)
                CirqaDatabase(context).use { database ->
                    SleepPhaseRetention.apply(database.writableDatabase, ZoneOffset.UTC, now + 5_000_000L, days = 1)
                }
            }
            val fitFuture = operations.submit<Int> {
                startWorkers.await(15, TimeUnit.SECONDS)
                releaseBulk.await(15, TimeUnit.SECONDS)
                Thread.sleep(160)
                CirqaDatabase(context).use { database ->
                    database.commitFitFile(
                        sourceSha256 = fitSha,
                        fileBytes = 1024L,
                        relativePath = "verified_fit/$fitSha.fit",
                        validatedAtEpochMillis = now - 1_000L,
                        decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                        profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                        observations = fitObservations,
                        deviceKey = "mixed-fit-device",
                    )
                }
            }

            // Let offers fill the bounded queue while the bulk transaction holds the fair write gate, then release.
            startWorkers.countDown()
            val fillDeadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < fillDeadline &&
                (!fullQueueObserved.get() || admissionRejected.get() < 25)) {
                Thread.sleep(5)
            }
            assertTrue("queue must reach its configured capacity during bulk lock", fullQueueObserved.get())
            assertTrue("overflow must be rejected explicitly, not silently dropped", admissionRejected.get() >= 25)
            Thread.sleep(150)
            releaseBulk.countDown()
            futures.forEach { it.get(45, TimeUnit.SECONDS) }
            assertTrue("producer errors: $produceErrors", produceErrors.isEmpty())

            // Stop admission after the last offer, drain every accepted task, then close the owned helper.
            queue.shutdown { drainCallback.countDown() }
            val afterShutdown = queue.submit { LiveWriteOutcome.NOT_PERSISTED }
            assertFalse("shutdown must reject new admission explicitly", afterShutdown.accepted)
            assertTrue("queue drain callback must fire after all accepted tasks complete",
                drainCallback.await(30, TimeUnit.SECONDS))
            assertTrue("live writer executor did not terminate",
                liveExecutor.awaitTermination(30, TimeUnit.SECONDS))
            val drained = queue.snapshot()
            val historyResult = historyFuture.get(20, TimeUnit.SECONDS)
            historyPersisted = historyResult[0]
            historyDuplicates = historyResult[1]
            fitCommitted = fitFuture.get(20, TimeUnit.SECONDS)
            retentionRemoved = retentionFuture.get(20, TimeUnit.SECONDS)
            val backupResult = backupFuture.get(20, TimeUnit.SECONDS)
            backupMs = ms(backupResult.first)
            backupBytes = backupResult.second
            backupEvents = backupResult.third

            liveStore.close()
            val postDrainSnapshot = queue.snapshot()
            assertEquals("nothing may remain in flight after drain", 0, postDrainSnapshot.inFlight)
            assertEquals("all accepted offers must complete with a callback", accepted.get(), completedOffers.get())
            assertEquals("no accepted live write may fail during coordinated mixed load", 0, failedOutcomes.get())
            assertEquals("no task may be rejected after admission", 0, executorRejectedOutcomes.get())
            assertEquals(accepted.get(), persistedOutcomes.get())
            assertEquals(accepted.get().toLong(), postDrainSnapshot.finished)
            assertEquals(accepted.get().toLong(), postDrainSnapshot.persisted)
            assertEquals(0L, postDrainSnapshot.failed)
            assertEquals(accepted.get() + admissionRejected.get(), offersTotal)
            assertEquals(admissionRejected.get() + 1, postDrainSnapshot.rejected.toInt())
            assertTrue(postDrainSnapshot.peakInFlight <= capacity)
            assertEquals(capacity, postDrainSnapshot.peakInFlight)
            assertTrue("accepted offers must be non-zero for meaningful percentiles", accepted.get() > 0)
            assertEquals("long canonical history must persist all unique rows", 400, historyPersisted)
            assertEquals("duplicate canonical record must be reported as duplicate", 1, historyDuplicates)
            assertEquals("synthetic FIT rows must commit", fitRows, fitCommitted)
            assertEquals("retention must remove seeded old sleep rows", oldSleep.size.toLong(), retentionRemoved)
            assertTrue("concurrent backup must produce a non-empty archive", backupBytes > 0)
            assertTrue("concurrent backup must complete with timing", backupMs > 0.0)

            val waitValues = waitSamplesNs.toList()
            val executionValues = executionSamplesNs.toList()
            val endToEndValues = endToEndSamplesNs.toList()
            assertEquals(accepted.get(), waitValues.size)
            assertEquals(accepted.get(), executionValues.size)
            assertEquals(accepted.get(), endToEndValues.size)
            val maxWaitMs = ms(waitValues.maxOrNull() ?: 0L)
            val p50WaitMs = percentileMs(waitValues, 0.50)
            val p95WaitMs = percentileMs(waitValues, 0.95)
            val p99WaitMs = percentileMs(waitValues, 0.99)
            val maxWriteMs = ms(executionValues.maxOrNull() ?: 0L)
            val p50WriteMs = percentileMs(executionValues, 0.50)
            val p95WriteMs = percentileMs(executionValues, 0.95)
            val p99WriteMs = percentileMs(executionValues, 0.99)
            assertTrue("accepted live tasks must observe the long bulk write wait", maxWaitMs >= 100.0)
            assertTrue(p99WaitMs >= p95WaitMs && p95WaitMs >= p50WaitMs)
            assertTrue(maxWaitMs >= p99WaitMs)

            CirqaDatabase(context).use { database ->
                assertEquals("only accepted live offers may appear as event rows", accepted.get().toLong(), database.eventCount())
                val duplicateRows = database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) - COUNT(DISTINCT line_sha256) FROM events", null
                ).use { it.moveToFirst(); it.getLong(0) }
                assertEquals("no duplicate persisted event rows", 0L, duplicateRows)
                val sequences = database.readingLines().map { JSONObject(it).getInt("sequence") }.toSet()
                assertEquals("persisted live sequences must equal accepted offers", accepted.get(), sequences.size)
                assertEquals("ok", database.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }

            println(
                "WRITEGATE_MIXED_LOAD offers=$offersTotal accepted=${accepted.get()} " +
                    "rejected=${admissionRejected.get()} persisted=${persistedOutcomes.get()} " +
                    "failed=${failedOutcomes.get()} duplicates=0 historyPersisted=$historyPersisted " +
                    "historyDuplicates=$historyDuplicates fitPersisted=$fitCommitted " +
                    "retentionRemoved=$retentionRemoved backupEvents=$backupEvents backupBytes=$backupBytes " +
                    "backupMs=${"%.2f".format(java.util.Locale.ROOT, backupMs)} " +
                    "maxQueue=$capacity peakQueue=${postDrainSnapshot.peakInFlight} " +
                    "waitMs[p50,p95,p99,max]=[" +
                    "${"%.2f".format(java.util.Locale.ROOT, p50WaitMs)}," +
                    "${"%.2f".format(java.util.Locale.ROOT, p95WaitMs)}," +
                    "${"%.2f".format(java.util.Locale.ROOT, p99WaitMs)}," +
                    "${"%.2f".format(java.util.Locale.ROOT, maxWaitMs)}] " +
                    "writeMs[p50,p95,p99,max]=[" +
                    "${"%.2f".format(java.util.Locale.ROOT, p50WriteMs)}," +
                    "${"%.2f".format(java.util.Locale.ROOT, p95WriteMs)}," +
                    "${"%.2f".format(java.util.Locale.ROOT, p99WriteMs)}," +
                    "${"%.2f".format(java.util.Locale.ROOT, maxWriteMs)}] " +
                    "endToEndMs[p50,p95,p99,max]=[" +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(endToEndValues, 0.50))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(endToEndValues, 0.95))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(endToEndValues, 0.99))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, ms(endToEndValues.maxOrNull() ?: 0L))}] " +
                    "queueWaitTotalMs=${postDrainSnapshot.totalQueueWaitMs} " +
                    "queueWaitMaxMs=${postDrainSnapshot.maxQueueWaitMs} " +
                    "queueExecTotalMs=${postDrainSnapshot.totalExecutionMs} " +
                    "queueExecMaxMs=${postDrainSnapshot.maxExecutionMs} " +
                    "scope=synthetic_sqlite_no_hardware_no_energy"
            )
        } finally {
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            releaseBulk.countDown()
            startWorkers.countDown()
            queue.shutdown()
            producers.shutdownNow()
            operations.shutdownNow()
            liveExecutor.shutdownNow()
            try { liveStore.close() } catch (_: Throwable) { }
            context.clearPrefs()
            root.deleteRecursively()
        }
    }

    @Test
    fun cancelledCanonicalImportWaitingForWriteGateReturnsNoFalsePersistenceOrDuplicate() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "writegate-cancel-").toFile()
        val context = IsolatedContext(base, root, "writegate-cancel-${System.nanoTime()}")
        val gateHeld = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        val holder = Executors.newSingleThreadExecutor()
        val waiter = Executors.newSingleThreadExecutor()
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            holder.submit {
                CirqaSqliteWriteGate.withWrite {
                    gateHeld.countDown()
                    releaseGate.await(10, TimeUnit.SECONDS)
                }
            }
            assertTrue(gateHeld.await(10, TimeUnit.SECONDS))
            val cancelled = AtomicBoolean(false)
            val records = listOf(
                historyRecord(90, 1, 2_000_000L),
                historyRecord(90, 2, 2_001_000L),
            )
            val store = DatabaseCanonicalObservationStore(context)
            try {
                val future = waiter.submit<CanonicalObservationWriteReport> {
                    store.appendAtomic(records, cancelled = { cancelled.get() })
                }
                // Cancel while the caller is waiting for the fair write gate; no rows may be persisted or confirmed.
                Thread.sleep(100)
                cancelled.set(true)
                releaseGate.countDown()
                val report = future.get(10, TimeUnit.SECONDS)
                assertFalse("cancelled waiting import must not be committed", report.committed)
                assertTrue(report.cancelled)
                assertEquals(0, report.persistedCount)
                assertEquals(0, report.insertedCount)
                assertEquals(records.size, report.rolledBackCount)
                CirqaDatabase(context).use { database ->
                    assertEquals(0L, database.readableDatabase.rawQuery(
                        "SELECT COUNT(*) FROM observations WHERE sample_id LIKE 'mixed-history-90-%'", null
                    ).use { it.moveToFirst(); it.getLong(0) })
                }
            } finally {
                store.close()
            }
        } finally {
            releaseGate.countDown()
            holder.shutdownNow()
            waiter.shutdownNow()
            context.clearPrefs()
            root.deleteRecursively()
        }
    }

    @Test
    fun synthetic20HzBurstWithConcurrentHistoryImportAndBackupHasNoLossesAndStaysBounded() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "writegate-realistic-").toFile()
        val context = IsolatedContext(base, root, "writegate-real-${System.nanoTime()}")
        val offersTotal = 40
        val capacity = 64
        val historyRecords = 80
        val liveStore = CirqaDatabaseEventLineStore(context)
        val liveLog = CirqaLocalLog(liveStore)
        val liveExecutor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = liveExecutor, capacity = capacity)
        liveLog.onAppendMetrics = { metrics ->
            queue.recordStoreMetrics(metrics.sqliteCallNs, metrics.busyRetryWaitNs, metrics.busyRetries)
        }
        val maintenance = Executors.newFixedThreadPool(2)
        val offerProducer = Executors.newSingleThreadExecutor()
        val accepted = AtomicInteger(0)
        val rejected = AtomicInteger(0)
        val persisted = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val completed = AtomicInteger(0)
        val waitSamplesNs = ConcurrentLinkedQueue<Long>()
        val writeSamplesNs = ConcurrentLinkedQueue<Long>()
        val historyGatePhases = ConcurrentLinkedQueue<Pair<DatabaseCanonicalObservationStore.AtomicWritePhase, Long>>()
        val backupPhaseTimes = ConcurrentLinkedQueue<Pair<BackupProgress.Phase, Long>>()
        val committedLiveSequences = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        val backupArchiveRef = java.util.concurrent.atomic.AtomicReference<ByteArray?>()
        val drain = CountDownLatch(1)
        val historyStartedInsideGate = CountDownLatch(1)
        val releaseHistoryGate = CountDownLatch(1)
        val historyCompleted = CountDownLatch(1)
        val firstLiveOfferSubmitted = CountDownLatch(1)
        val fourLivePersisted = CountDownLatch(1)
        val releaseBackup = CountDownLatch(1)
        val backupSnapshotObserved = CountDownLatch(1)
        val producerCompleted = CountDownLatch(1)
        val historyGateAcquired = AtomicBoolean(false)
        val now = System.currentTimeMillis()
        val historySampleIds = (0 until historyRecords).map { "mixed-history-200-$it" }
        val seedSampleId = "mixed-history-199-1"
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            // Pre-existing confirmed row: it must be present in every later backup snapshot.
            val seedReport = DatabaseCanonicalObservationStore(context).use { store ->
                store.appendAtomic(listOf(historyRecord(199, 1, now - 900_000L)))
            }
            assertTrue("synthetic backup seed must commit", seedReport.committed)
            assertEquals(1, seedReport.persistedCount)
            DatabaseCanonicalObservationStore.atomicWritePhaseForTest = { phase ->
                historyGatePhases.add(phase to System.nanoTime())
                if (phase == DatabaseCanonicalObservationStore.AtomicWritePhase.GATE_ACQUIRED) {
                    historyGateAcquired.set(true)
                }
            }
            // Real controlled hold: beforeCommitForTest runs after the history rows were inserted while the
            // fair WriteGate and the SQLite transaction are still held. The history thread cannot release
            // that gate until this test opens releaseHistoryGate.
            DatabaseCanonicalObservationStore.beforeCommitForTest = {
                historyStartedInsideGate.countDown()
                assertTrue("test did not release held history transaction",
                    releaseHistoryGate.await(15, TimeUnit.SECONDS))
            }
            val history = maintenance.submit<LongArray> {
                val started = System.nanoTime()
                val records = historySampleIds.mapIndexed { index, _ ->
                    historyRecord(200, index, now - 600_000L + index * 1_000L,
                        GenericObservationProvenance(
                            vendor = "realistic-vendor", protocol = "realistic-protocol",
                            decoderVersion = "realistic-decoder", sourceKind = GenericObservationSourceKind.HISTORY,
                            qualityCode = "UNATTESTED", timeBasis = "DEVICE_CLOCK", schemaVersion = 1,
                        ))
                }
                try {
                    val report = DatabaseCanonicalObservationStore(context).use { it.appendAtomic(records) }
                    assertTrue("synthetic background history import must commit", report.committed)
                    assertEquals("synthetic history must persist all expected rows", historyRecords, report.persistedCount)
                    longArrayOf(report.persistedCount.toLong(), (System.nanoTime() - started) / 1_000_000L)
                } finally {
                    historyCompleted.countDown()
                }
            }
            val backup = maintenance.submit<LongArray> {
                assertTrue("backup start gate", releaseBackup.await(15, TimeUnit.SECONDS))
                val archive = ByteArrayOutputStream()
                val started = System.nanoTime()
                val observedPhases = java.util.concurrent.atomic.AtomicReference<BackupProgress.Phase?>(null)
                val report = DatabaseBackup.write(context, archive, BackupProgress { phase, _, _ ->
                    if (observedPhases.getAndSet(phase) != phase) backupPhaseTimes.add(phase to System.nanoTime())
                    if (phase == BackupProgress.Phase.SNAPSHOT) backupSnapshotObserved.countDown()
                })
                val bytes = archive.toByteArray()
                backupArchiveRef.set(bytes)
                longArrayOf(
                    (System.nanoTime() - started) / 1_000_000L,
                    bytes.size.toLong(),
                    report.events,
                    report.canonicalReadings,
                )
            }
            assertTrue("history writer must be blocked inside the fair WriteGate before the burst starts",
                historyStartedInsideGate.await(15, TimeUnit.SECONDS))
            assertTrue("history must actually hold the acquired WriteGate", historyGateAcquired.get())
            val producer = offerProducer.submit {
                try {
                    for (sequence in 0 until offersTotal) {
                        if (sequence == 8) {
                            // The burst cannot finish before the backup snapshot has been fixed: at least 31 more
                            // 50-ms offers remain after this barrier.
                            assertTrue("backup snapshot must run during the live burst",
                                backupSnapshotObserved.await(15, TimeUnit.SECONDS))
                        }
                        val submittedNs = System.nanoTime()
                        val result = queue.submit(
                            onComplete = { completion ->
                                completed.incrementAndGet()
                                when (completion) {
                                    LiveWriteTaskResult.PERSISTED -> {
                                        committedLiveSequences += sequence
                                        if (persisted.incrementAndGet() >= 4) fourLivePersisted.countDown()
                                    }
                                    LiveWriteTaskResult.NOT_PERSISTED, LiveWriteTaskResult.FAILED,
                                    LiveWriteTaskResult.REJECTED -> failed.incrementAndGet()
                                }
                            }
                        ) {
                            val startedNs = System.nanoTime()
                            waitSamplesNs.add(startedNs - submittedNs)
                            val ok = liveLog.append("reading", mapOf(
                                "service" to 6, "bpm" to (60 + sequence % 35),
                                "sequence" to sequence, "synthetic" to true, "phase" to "synthetic_20hz_burst",
                            ))
                            writeSamplesNs.add(System.nanoTime() - startedNs)
                            if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                        }
                        if (result.accepted) accepted.incrementAndGet() else rejected.incrementAndGet()
                        if (sequence == 0) firstLiveOfferSubmitted.countDown()
                        Thread.sleep(50) // synthetic 20-Hz burst profile; not a measured CIRQA cadence
                    }
                } finally {
                    producerCompleted.countDown()
                }
            }
            assertTrue("first live offer must be submitted while history is held in the gate",
                firstLiveOfferSubmitted.await(15, TimeUnit.SECONDS))
            assertEquals("history must still be blocked before burst overlap is confirmed", 1L, releaseHistoryGate.count)
            assertEquals("history must not have completed before burst overlap is confirmed", 1L, historyCompleted.count)
            releaseHistoryGate.countDown()
            assertTrue("history import must finish after gate release", historyCompleted.await(20, TimeUnit.SECONDS))
            val historyResult = history.get(20, TimeUnit.SECONDS)
            val historyPersisted = historyResult[0].toInt()
            val historyMs = historyResult[1]
            assertTrue("at least four live writes must commit before backup starts", fourLivePersisted.await(20, TimeUnit.SECONDS))
            val requiredLiveBeforeBackup = committedLiveSequences.toSet().sorted()
            assertTrue("test needs concrete committed live markers before backup", requiredLiveBeforeBackup.size >= 4)
            releaseBackup.countDown()
            assertTrue("backup snapshot must be fixed during the live burst",
                backupSnapshotObserved.await(20, TimeUnit.SECONDS))
            assertTrue("producer must still be running when the backup snapshot is fixed", producerCompleted.count == 1L)
            assertTrue("live burst must finish", producerCompleted.await(30, TimeUnit.SECONDS))
            producer.get(5, TimeUnit.SECONDS)
            queue.shutdown { drain.countDown() }
            assertTrue("realistic queue drain must finish", drain.await(20, TimeUnit.SECONDS))
            assertTrue("live writer must terminate", liveExecutor.awaitTermination(20, TimeUnit.SECONDS))
            val backupResult = backup.get(20, TimeUnit.SECONDS)
            val backupMs = backupResult[0]
            val backupBytes = backupResult[1]
            val backupEvents = backupResult[2]
            val backupCanonical = backupResult[3]
            val archiveEntries = zipEntryTexts(requireNotNull(backupArchiveRef.get()))
            val backupEventSequences = archiveEntries.getValue("cirqa_events.jsonl").lineSequence()
                .filter { it.isNotBlank() }.map { JSONObject(it).getInt("sequence") }.toSet()
            val backupCanonicalIds = archiveEntries.getValue("canonical_observations.jsonl").lineSequence()
                .filter { it.isNotBlank() }.map { JSONObject(it).getString("sample_id") }.toSet()
            val backupPhases = backupPhaseTimes.toList().toMap()
            val backupSnapshotMs = backupPhases[BackupProgress.Phase.WRITE]
                ?.minus(backupPhases[BackupProgress.Phase.SNAPSHOT] ?: 0L)
                ?.div(1_000_000L)
            val backupArchiveMs = backupPhases[BackupProgress.Phase.COPY]
                ?.minus(backupPhases[BackupProgress.Phase.WRITE] ?: 0L)
                ?.div(1_000_000L)
            val snapshot = queue.snapshot()
            liveStore.close()
            val phaseTimes = historyGatePhases.toList().toMap()
            val helperOpenMs = phaseTimes[DatabaseCanonicalObservationStore.AtomicWritePhase.GATE_REQUESTED]
                ?.minus(phaseTimes[DatabaseCanonicalObservationStore.AtomicWritePhase.PREPARED] ?: 0L)
                ?.div(1_000_000L)
            val gateWaitMs = phaseTimes[DatabaseCanonicalObservationStore.AtomicWritePhase.GATE_ACQUIRED]
                ?.minus(phaseTimes[DatabaseCanonicalObservationStore.AtomicWritePhase.GATE_REQUESTED] ?: 0L)
                ?.div(1_000_000L)
            val gateHoldMs = phaseTimes[DatabaseCanonicalObservationStore.AtomicWritePhase.GATE_RELEASED]
                ?.minus(phaseTimes[DatabaseCanonicalObservationStore.AtomicWritePhase.GATE_ACQUIRED] ?: 0L)
                ?.div(1_000_000L)

            assertEquals("all synthetic burst offers accepted", offersTotal, accepted.get())
            assertEquals("no overflow in synthetic burst", 0, rejected.get())
            assertEquals("all accepted burst writes persisted", offersTotal, persisted.get())
            assertEquals("no failed/rejected write task", 0, failed.get())
            assertEquals(offersTotal, completed.get())
            assertEquals(0, snapshot.inFlight)
            assertEquals(historyRecords, historyPersisted)
            assertTrue("concurrent backup must capture a non-empty archive snapshot", backupBytes > 0)
            assertNotNull("backup snapshot/VACUUM phase must be timed", backupSnapshotMs)
            assertNotNull("backup archive phase must be timed", backupArchiveMs)
            assertTrue("backup must contain the seeded canonical row", backupCanonicalIds.contains(seedSampleId))
            assertTrue("backup must contain all history rows committed before its snapshot; missing=" +
                (historySampleIds.toSet() - backupCanonicalIds),
                backupCanonicalIds.containsAll(historySampleIds))
            assertEquals("backup report must match canonical archive lines", backupCanonical.toInt(), backupCanonicalIds.size)
            assertTrue("backup must contain every live event committed before backup release; missing=" +
                (requiredLiveBeforeBackup.toSet() - backupEventSequences),
                backupEventSequences.containsAll(requiredLiveBeforeBackup))
            assertEquals("backup report must match live event archive lines", backupEvents.toInt(), backupEventSequences.size)
            assertTrue("backup snapshot cannot contain more live events than the burst offered",
                backupEventSequences.size <= offersTotal)
            println(
                "WRITEGATE_BURST_PROFILE offers=$offersTotal accepted=${accepted.get()} " +
                    "rejected=${rejected.get()} persisted=${persisted.get()} failed=${failed.get()} " +
                    "historyPersisted=$historyPersisted historyMs=$historyMs " +
                    "historyHelperOpenMs=$helperOpenMs historyGateWaitMs=$gateWaitMs historyGateHoldMs=$gateHoldMs " +
                    "backupEvents=$backupEvents backupCanonical=$backupCanonical " +
                    "backupSnapshotMs=$backupSnapshotMs backupArchiveMs=$backupArchiveMs " +
                    "backupMs=$backupMs backupBytes=$backupBytes peakQueue=${snapshot.peakInFlight} " +
                    "maxTaskLatencyMs=${snapshot.maxTaskLatencyMs} maxQueueWaitMs=${snapshot.maxQueueWaitMs} " +
                    "maxExecutionMs=${snapshot.maxExecutionMs} maxStoreCallMs=${snapshot.maxStoreCallMs} " +
                    "maxCallbackMs=${snapshot.maxCallbackMs} busyRetries=${snapshot.busyRetries} " +
                    "busyRetryWaitMs=${snapshot.totalBusyRetryWaitMs} activePhase=${snapshot.phase} " +
                    "activePhaseMs=${snapshot.activePhaseMs} requiredLiveBeforeBackup=${requiredLiveBeforeBackup.size} " +
                    "scope=synthetic_20hz_burst_with_import_and_backup",
            )
            assertEquals(offersTotal.toLong(), snapshot.persisted)
            CirqaDatabase(context).use { db ->
                assertEquals(offersTotal.toLong(), db.eventCount())
                val persistedSequences = db.readingLines().map { JSONObject(it).getInt("sequence") }
                assertEquals(offersTotal, persistedSequences.size)
                assertEquals("no accepted synthetic live write may be duplicated", offersTotal, persistedSequences.toSet().size)
                assertEquals((0 until offersTotal).toList(), persistedSequences.sorted())
                assertEquals(historyRecords.toLong(), db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM generic_observation_provenance WHERE sample_id LIKE 'mixed-history-200-%'", null
                ).use { it.moveToFirst(); it.getLong(0) })
                assertEquals("ok", db.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }
            // Review #40 finding A: the original mixed-load health contract stays restored until the
            // control instance decides on the proposed alternative (see WRITEGATE_PEAK10_INVESTIGATION.md).
            assertTrue(
                "existing mixed-load peak queue must stay at or below 8 (peak=${snapshot.peakInFlight}, " +
                    "maxQueueWaitMs=${snapshot.maxQueueWaitMs}, maxExecutionMs=${snapshot.maxExecutionMs}, " +
                    "maxStoreCallMs=${snapshot.maxStoreCallMs}, maxCallbackMs=${snapshot.maxCallbackMs}, " +
                    "historyGateWaitMs=$gateWaitMs, historyGateHoldMs=$gateHoldMs, " +
                    "backupSnapshotMs=$backupSnapshotMs, backupArchiveMs=$backupArchiveMs, backupMs=$backupMs)",
                snapshot.peakInFlight <= 8,
            )
            val waits = waitSamplesNs.toList()
            val writes = writeSamplesNs.toList()
            assertEquals(offersTotal, waits.size)
            assertEquals(offersTotal, writes.size)
            println(
                "WRITEGATE_SYNTHETIC_20HZ_PROFILE offers=$offersTotal accepted=${accepted.get()} " +
                    "rejected=${rejected.get()} persisted=${persisted.get()} failed=${failed.get()} " +
                    "historyPersisted=$historyPersisted backupEvents=$backupEvents backupCanonical=$backupCanonical " +
                    "backupMs=${"%.2f".format(java.util.Locale.ROOT, backupMs.toDouble())} backupBytes=$backupBytes " +
                    "maxQueue=$capacity peakQueue=${snapshot.peakInFlight} " +
                    "waitMs[p50,p95,p99,max]=[" +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(waits, 0.50))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(waits, 0.95))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(waits, 0.99))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, ms(waits.maxOrNull() ?: 0L))}] " +
                    "writeMs[p50,p95,p99,max]=[" +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(writes, 0.50))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(writes, 0.95))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, percentileMs(writes, 0.99))}," +
                    "${"%.2f".format(java.util.Locale.ROOT, ms(writes.maxOrNull() ?: 0L))}] " +
                    "scope=synthetic_sqlite_no_hardware_no_energy"
            )
        } finally {
            DatabaseCanonicalObservationStore.beforeCommitForTest = null
            DatabaseCanonicalObservationStore.atomicWritePhaseForTest = null
            releaseHistoryGate.countDown()
            releaseBackup.countDown()
            queue.shutdown()
            maintenance.shutdownNow()
            offerProducer.shutdownNow()
            liveExecutor.shutdownNow()
            try { liveStore.close() } catch (_: Throwable) { }
            context.clearPrefs()
            root.deleteRecursively()
        }
    }

    @Test
    fun successSeriesReadDuring20HzLiveOffersKeepsQueueBoundedAndPersistsEveryAcceptedWrite() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "writegate-streak-").toFile()
        val context = IsolatedContext(base, root, "writegate-streak-${System.nanoTime()}")
        val offersTotal = 40
        val capacity = 64
        val liveStore = CirqaDatabaseEventLineStore(context)
        val liveLog = CirqaLocalLog(liveStore)
        val liveExecutor = Executors.newSingleThreadExecutor()
        val queue = BoundedLiveWriteQueue(executor = liveExecutor, capacity = capacity)
        val readExecutor = Executors.newSingleThreadExecutor()
        val readStarted = CountDownLatch(1)
        val writerEntered = CountDownLatch(1)
        val drain = CountDownLatch(1)
        val accepted = AtomicInteger()
        val persisted = AtomicInteger()
        val failed = AtomicInteger()
        val waitSamplesNs = ConcurrentLinkedQueue<Long>()
        val now = System.currentTimeMillis()
        val day = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate()
        var writeGateHeld = false
        try {
            val seed = (0 until 5_000).map { index ->
                historyRecord(201, index, now - 5L * 24L * 60L * 60L * 1_000L + index * 1_000L)
            }
            val seedReport = DatabaseCanonicalObservationStore(context).use { it.appendAtomic(seed) }
            assertTrue("isolated canonical seed must commit", seedReport.committed)
            assertEquals(5_000, seedReport.persistedCount)

            CirqaSqliteWriteGate.lock.lock()
            writeGateHeld = true
            val read = readExecutor.submit<Long> {
                readStarted.countDown()
                val started = System.nanoTime()
                DatabaseGamificationReadPort(context).read(day, day, ZoneOffset.UTC, day, day)
                (System.nanoTime() - started) / 1_000_000L
            }
            assertTrue("success-series read did not start", readStarted.await(5, TimeUnit.SECONDS))
            val refreshDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!read.isDone && UnifiedMeasurements.runningRefreshMs() == null &&
                System.nanoTime() < refreshDeadlineNs
            ) Thread.sleep(1)
            val refreshWasObserved = UnifiedMeasurements.runningRefreshMs() != null

            val firstSubmitNs = System.nanoTime()
            val first = queue.submit(
                onComplete = { outcome ->
                    when (outcome) {
                        LiveWriteTaskResult.PERSISTED -> persisted.incrementAndGet()
                        else -> failed.incrementAndGet()
                    }
                },
            ) {
                writerEntered.countDown()
                if (liveLog.append("reading", mapOf(
                        "service" to 6, "bpm" to 72, "sequence" to 0, "synthetic" to true,
                        "phase" to "success_series_read_20hz",
                    ))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
            }
            assertTrue(first.accepted)
            accepted.incrementAndGet()
            assertTrue("live writer did not reach the coordinated store", writerEntered.await(5, TimeUnit.SECONDS))
            val writerGateDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (CirqaSqliteWriteGate.lock.queueLength < 1 && System.nanoTime() < writerGateDeadlineNs) {
                Thread.sleep(1)
            }
            assertTrue(
                "the coordinated test gate must have at least the live writer queued",
                CirqaSqliteWriteGate.lock.queueLength >= 1,
            )
            CirqaSqliteWriteGate.lock.unlock()
            writeGateHeld = false

            for (sequence in 1 until offersTotal) {
                val targetNs = firstSubmitNs + sequence * TimeUnit.MILLISECONDS.toNanos(50)
                while (System.nanoTime() < targetNs) Thread.sleep(1)
                val result = queue.submit(
                    onComplete = { outcome ->
                        when (outcome) {
                            LiveWriteTaskResult.PERSISTED -> persisted.incrementAndGet()
                            else -> failed.incrementAndGet()
                        }
                    },
                ) {
                    val startedNs = System.nanoTime()
                    waitSamplesNs.add(startedNs - targetNs)
                    if (liveLog.append("reading", mapOf(
                            "service" to 6, "bpm" to 72 + sequence % 20,
                            "sequence" to sequence, "synthetic" to true,
                            "phase" to "success_series_read_20hz",
                        ))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                }
                if (result.accepted) accepted.incrementAndGet() else failed.incrementAndGet()
                Thread.sleep(50)
            }
            queue.shutdown { drain.countDown() }
            assertTrue("success-series mixed-load queue did not drain", drain.await(20, TimeUnit.SECONDS))
            assertTrue(liveExecutor.awaitTermination(20, TimeUnit.SECONDS))
            val readMs = read.get(20, TimeUnit.SECONDS)
            val snapshot = queue.snapshot()
            liveStore.close()

            assertEquals(offersTotal, accepted.get())
            assertEquals(offersTotal, persisted.get())
            assertEquals(0, failed.get())
            assertEquals(0, snapshot.inFlight)
            // Review #40 finding A: original mixed-load health contract restored pending control decision.
            assertTrue(
                "success-series read must not push the 20-Hz queue over 8 " +
                    "(peak=${snapshot.peakInFlight}, maxQueueWaitMs=${snapshot.maxQueueWaitMs}, " +
                    "maxExecutionMs=${snapshot.maxExecutionMs}, maxStoreCallMs=${snapshot.maxStoreCallMs}, readMs=$readMs)",
                snapshot.peakInFlight <= 8,
            )
            var projectionRows = 0L
            CirqaDatabase(context).use { db ->
                assertEquals(offersTotal.toLong(), db.eventCount())
                val persistedSequences = db.readingLines().map { JSONObject(it).getInt("sequence") }
                assertEquals(offersTotal, persistedSequences.size)
                assertEquals(offersTotal, persistedSequences.toSet().size)
                assertEquals((0 until offersTotal).toList(), persistedSequences.sorted())
                val hasProjection = db.readableDatabase.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='unified_measurements'", null,
                ).use { it.moveToFirst() }
                projectionRows = if (hasProjection) db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM unified_measurements WHERE origin='import'", null,
                ).use { it.moveToFirst(); it.getLong(0) } else 0L
                if (refreshWasObserved) assertEquals(5_000L, projectionRows)
                assertEquals("ok", db.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }
            println(
                "WRITEGATE_SUCCESS_SERIES_PROFILE offers=$offersTotal accepted=${accepted.get()} " +
                    "persisted=${persisted.get()} failed=${failed.get()} readMs=$readMs " +
                    "refreshObserved=$refreshWasObserved projectionRows=$projectionRows canonicalSeedRows=5000 " +
                    "peakQueue=${snapshot.peakInFlight} maxQueueWaitMs=${snapshot.maxQueueWaitMs} " +
                    "maxExecutionMs=${snapshot.maxExecutionMs} maxStoreCallMs=${snapshot.maxStoreCallMs} " +
                    "maxCallbackMs=${snapshot.maxCallbackMs} busyRetries=${snapshot.busyRetries} " +
                    "scope=synthetic_20hz_with_success_series_read",
            )
        } finally {
            if (writeGateHeld && CirqaSqliteWriteGate.lock.isHeldByCurrentThread) {
                CirqaSqliteWriteGate.lock.unlock()
            }
            queue.shutdown()
            readExecutor.shutdownNow()
            liveExecutor.shutdownNow()
            try { liveStore.close() } catch (_: Throwable) { }
            context.clearPrefs()
            root.deleteRecursively()
        }
    }

    @Test
    fun productiveCanonicalSessionWritesRespectFairWriteGateAndKeepRecoveryGate() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "writegate-productive-").toFile()
        val context = IsolatedContext(base, root, "writegate-prod-${System.nanoTime()}")
        val suffix = System.nanoTime().toString()
        val deviceId = "q6-productive-$suffix"
        val identity = WearableIdentity(deviceId)
        val now = System.currentTimeMillis()
        val spec = VirtualDeviceSpec(
            identity = identity,
            capabilities = setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
            liveMetrics = setOf("heart_rate"),
            historicalMetrics = setOf("heart_rate"),
            history = listOf(VirtualObservationSample(
                "heart_rate", WearableValue.Integer(72), "bpm", now - 3_600_000L,
                receivedAtMs = now - 3_599_000L, sampleId = "$deviceId-hist-0",
            )),
        )
        val adapter = VirtualWearableAdapter(
            id = "q6-productive-adapter-$suffix", protocolId = "q6-productive-protocol",
            clock = VirtualClock(now), specs = listOf(spec),
        )
        val registry = WearableAdapterRegistry(listOf(adapter))
        val prefs = context.getSharedPreferences("cirqa_recorder_state", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            RecorderStorageRecoveryGate.resetProcessStateForTest()
            assertTrue(RecorderStorageRecoveryGate.recordCloseFailure(prefs))
            val recoveryBefore = prefs.all.toMap()
            assertTrue(RecorderStorageRecoveryGate.isRequired(prefs))

            val observer = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val session = WearableAdapters.openCanonicalSession(
                context, identity, { observer += it }, registry,
            ) as CanonicalWearableSession
            val raw = session.underlying as VirtualWearableSession
            val forwarded = CopyOnWriteArrayList<WearableEvent>()
            session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
            try {
                val holder = Executors.newSingleThreadExecutor()
                val writer = Executors.newSingleThreadExecutor()
                val gateHeld = CountDownLatch(1)
                val release = CountDownLatch(1)
                try {
                    holder.submit {
                        CirqaSqliteWriteGate.withWrite {
                            gateHeld.countDown()
                            release.await(10, TimeUnit.SECONDS)
                        }
                    }
                    assertTrue(gateHeld.await(10, TimeUnit.SECONDS))
                    val liveFuture = writer.submit<Boolean> {
                        raw.emitLive("heart_rate", WearableValue.Integer(73), "bpm",
                            measuredAtMs = now - 60_000L, receivedAtMs = now)
                    }
                    Thread.sleep(200)
                    assertFalse("productive live append must wait for held fair write gate", liveFuture.isDone)
                    release.countDown()
                    assertTrue(liveFuture.get(10, TimeUnit.SECONDS))
                    holder.shutdown()
                    assertTrue(holder.awaitTermination(5, TimeUnit.SECONDS))
                    val live = observer.filterIsInstance<CanonicalWearableWriteEvent.Live>().single()
                    assertTrue(live.outcome is CanonicalObservationWriteOutcome.Inserted)
                } finally {
                    release.countDown()
                    holder.shutdownNow()
                    writer.shutdownNow()
                }

                val historyHolder = Executors.newSingleThreadExecutor()
                val historyWriter = Executors.newSingleThreadExecutor()
                val historyGateHeld = CountDownLatch(1)
                val historyRelease = CountDownLatch(1)
                try {
                    historyHolder.submit {
                        CirqaSqliteWriteGate.withWrite {
                            historyGateHeld.countDown()
                            historyRelease.await(10, TimeUnit.SECONDS)
                        }
                    }
                    assertTrue(historyGateHeld.await(10, TimeUnit.SECONDS))
                    val historyFuture = historyWriter.submit<Boolean> {
                        session.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
                        raw.pumpHistory()
                        true
                    }
                    Thread.sleep(200)
                    assertFalse("productive history import must wait for held fair write gate", historyFuture.isDone)
                    historyRelease.countDown()
                    assertTrue(historyFuture.get(10, TimeUnit.SECONDS))
                    historyHolder.shutdown()
                    assertTrue(historyHolder.awaitTermination(5, TimeUnit.SECONDS))
                } finally {
                    historyRelease.countDown()
                    historyHolder.shutdownNow()
                    historyWriter.shutdownNow()
                }
                val history = observer.filterIsInstance<CanonicalWearableWriteEvent.History>().single()
                assertTrue(history.report.committed)
                assertEquals(1, history.report.persistedCount)
                assertTrue(forwarded.any { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            } finally {
                session.close()
            }
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                assertEquals(2L, db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations WHERE device_id = ?", arrayOf(deviceId)
                ).use { it.moveToFirst(); it.getLong(0) })
            }
            assertTrue("productive canonical writes must not clear the recovery gate",
                RecorderStorageRecoveryGate.isRequired(prefs))
            assertEquals("productive canonical writes must not mutate recovery/session markers",
                recoveryBefore, prefs.all.toMap())
        } finally {
            RecorderStorageRecoveryGate.resetProcessStateForTest()
            prefs.edit().clear().commit()
            context.clearPrefs()
            root.deleteRecursively()
        }
    }
}

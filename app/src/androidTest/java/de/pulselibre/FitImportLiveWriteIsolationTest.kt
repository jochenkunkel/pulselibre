package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Test
import org.junit.runner.RunWith

/** Proves live persistence survives both the pre-transaction FIT phase and actual SQLite writer contention. */
@RunWith(AndroidJUnit4::class)
class FitImportLiveWriteIsolationTest {
    @Test fun liveEventCommitsWhileVerifiedFitImportIsPausedAfterDecodeBeforeSqliteTransaction() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-live-write-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(root, "verified_fit")
        val queue = FitImportQueue(originals, File(root, "fit_import_queue"))
        val fit = syntheticHeartRateFit()
        val saved = queue.saveAndEnqueue(fit)
        val decodedBeforeCommit = CountDownLatch(1)
        val allowFitCommit = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()

        try {
            val import = worker.submit<FitImportQueue.Job> {
                queue.process(saved.sha256) { original ->
                    CirqaDatabase(context).use { database ->
                        checkNotNull(CirqaFitBackfill.importVerifiedFile(
                            original,
                            database,
                            "live-write-isolation-test",
                            onBeforeSqliteCommit = {
                                decodedBeforeCommit.countDown()
                                check(allowFitCommit.await(10, TimeUnit.SECONDS)) {
                                    "Timed out waiting to release FIT commit"
                                }
                            }
                        ))
                    }
                }
            }

            assertTrue("FIT decode must finish and reach its SQLite commit boundary",
                decodedBeforeCommit.await(10, TimeUnit.SECONDS))

            // This uses the production live event persistence path and an independent SQLite helper.
            // It must complete while the historical worker is still held before opening its write transaction.
            val liveAt = java.time.Instant.now().toString()
            assertTrue(CirqaLocalLog(context).append("reading", mapOf(
                "service" to 6,
                "received_at_utc" to liveAt,
                "bpm" to 72
            )))
            CirqaDatabase(context).use { database ->
                assertEquals(1L, database.eventCount())
                assertEquals(0, database.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ).size)
            }

            allowFitCommit.countDown()
            assertEquals(FitImportQueue.State.COMPLETE, import.get(10, TimeUnit.SECONDS).state)
            CirqaDatabase(context).use { database ->
                assertEquals(1L, database.eventCount())
                assertEquals(setOf(saved.sha256), database.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ))
                assertEquals(1, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations", null
                ).use { it.moveToFirst(); it.getInt(0) })
            }
            assertTrue("Verified original must remain available", File(originals, "${saved.sha256}.fit").isFile)
        } finally {
            allowFitCommit.countDown()
            worker.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test fun liveBurstPersistsAcrossShortActualFitWriteLock() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-live-short-lock-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(root, "verified_fit")
        val fitQueue = FitImportQueue(originals, File(root, "fit_import_queue"))
        val saved = fitQueue.saveAndEnqueue(syntheticHeartRateFit())
        val transactionStarted = CountDownLatch(1)
        val allowFitCommit = CountDownLatch(1)
        val importWorker = Executors.newSingleThreadExecutor()
        val liveWorker = Executors.newSingleThreadExecutor()
        val liveQueue = BoundedLiveWriteQueue(executor = liveWorker, capacity = 4)
        try {
            val fitTransactionStartedNs = AtomicLong(0L)
            val fitFinishedNs = AtomicLong(0L)
            val import = importWorker.submit<FitImportQueue.Job> {
                val result = fitQueue.process(saved.sha256) { original ->
                    CirqaDatabase(context).use { database ->
                        database.fitCommitAfterFirstWriteTestHook = { transactionDb ->
                            check(transactionDb.inTransaction()) { "FIT must hold its actual SQLite write transaction" }
                            fitTransactionStartedNs.set(System.nanoTime())
                            transactionStarted.countDown()
                            check(allowFitCommit.await(10, TimeUnit.SECONDS)) {
                                "Timed out waiting to release short FIT write transaction"
                            }
                        }
                        checkNotNull(CirqaFitBackfill.importVerifiedFile(
                            original,
                            database,
                            "live-short-fit-lock-test"
                        ))
                    }
                }
                fitFinishedNs.set(System.nanoTime())
                result
            }
            assertTrue("FIT must reach its actual SQLite write transaction",
                transactionStarted.await(10, TimeUnit.SECONDS))

            val liveLog = CirqaLocalLog(context)
            val metrics = CopyOnWriteArrayList<CirqaAppendMetrics>()
            val admissionToStartNs = CopyOnWriteArrayList<Long>()
            val admissionToPersistNs = CopyOnWriteArrayList<Long>()
            val liveOutcomes = CopyOnWriteArrayList<LiveWriteOutcome>()
            val liveFinished = CountDownLatch(4)
            val liveSqlStarting = CountDownLatch(1)
            liveLog.onAppendMetrics = { metrics.add(it) }
            repeat(4) { index ->
                val admittedAtNs = System.nanoTime()
                val submitted = liveQueue.submit(
                    onComplete = {
                        admissionToPersistNs.add(System.nanoTime() - admittedAtNs)
                        liveFinished.countDown()
                    }
                ) {
                    admissionToStartNs.add(System.nanoTime() - admittedAtNs)
                    liveSqlStarting.countDown()
                    val outcome = if (liveLog.append("reading", mapOf("service" to 6, "bpm" to (72 + index)))) {
                        LiveWriteOutcome.PERSISTED
                    } else {
                        LiveWriteOutcome.NOT_PERSISTED
                    }
                    liveOutcomes.add(outcome)
                    outcome
                }
                assertTrue("all four controlled live writes should be admitted", submitted.accepted)
            }
            assertTrue("live SQL must start while the FIT transaction is held",
                liveSqlStarting.await(10, TimeUnit.SECONDS))
            Thread.sleep(50L)
            val queueAtRelease = liveQueue.snapshot()
            val fitLockReleaseNs = System.nanoTime()
            allowFitCommit.countDown()

            assertTrue("live writes did not persist after short FIT lock release",
                liveFinished.await(10, TimeUnit.SECONDS))
            val fitResult = import.get(10, TimeUnit.SECONDS)
            assertEquals(FitImportQueue.State.COMPLETE, fitResult.state)
            liveQueue.shutdown()
            assertTrue("live writer did not drain", liveWorker.awaitTermination(10, TimeUnit.SECONDS))
            assertEquals(List(4) { LiveWriteOutcome.PERSISTED }, liveOutcomes.toList())
            assertEquals(4, metrics.size)
            assertTrue("short FIT overlap should not exhaust bounded live SQLite retries",
                metrics.all { it.busyRetries == 0 })
            assertEquals(4L, liveQueue.snapshot().persisted)
            assertEquals(0L, liveQueue.snapshot().failed)
            assertEquals(0L, liveQueue.snapshot().rejected)
            assertTrue("the live queue was occupied during the FIT lock", queueAtRelease.inFlight > 0)

            fun ms(ns: Long): String = "%.3f".format(java.util.Locale.ROOT, ns / 1_000_000.0)
            val sortedWaits = admissionToStartNs.sorted()
            val sortedPersistence = admissionToPersistNs.sorted()
            Log.i(
                "LiveFitContentionBenchmark",
                "SHORT_LOCK samples=4 fitLockHeldMs=${ms(fitLockReleaseNs - fitTransactionStartedNs.get())} " +
                    "fitCompletionAfterReleaseMs=${ms(fitFinishedNs.get() - fitLockReleaseNs)} " +
                    "queuePeak=${queueAtRelease.peakInFlight} queueDepthAtRelease=${queueAtRelease.inFlight} " +
                    "queueWaitMs[p50,p95,max]=[${ms(sortedWaits[1])},${ms(sortedWaits[3])},${ms(sortedWaits.last())}] " +
                    "appendMs[p50,p95,max]=[${ms(metrics.map { it.elapsedNs }.sorted()[1])}," +
                    "${ms(metrics.map { it.elapsedNs }.sorted()[3])},${ms(metrics.maxOf { it.elapsedNs })}] " +
                    "admissionToPersistMs[p50,p95,max]=[${ms(sortedPersistence[1])}," +
                    "${ms(sortedPersistence[3])},${ms(sortedPersistence.last())}] " +
                    "busyRetries=${metrics.sumOf { it.busyRetries }} persisted=${liveQueue.snapshot().persisted}"
            )
            CirqaDatabase(context).use { database ->
                assertEquals(4L, database.eventCount())
                assertEquals(1, database.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ).size)
                assertEquals("ok", database.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }
            assertTrue("Verified FIT original must remain available", File(originals, "${saved.sha256}.fit").isFile)
        } finally {
            allowFitCommit.countDown()
            liveQueue.shutdown()
            importWorker.shutdown()
            if (!importWorker.awaitTermination(10, TimeUnit.SECONDS)) importWorker.shutdownNow()
            if (!liveWorker.awaitTermination(10, TimeUnit.SECONDS)) liveWorker.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test fun liveEventRetriesAfterBusyDuringActualFitWriteTransactionWithoutDuplication() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-live-write-transaction-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(root, "verified_fit")
        val queue = FitImportQueue(originals, File(root, "fit_import_queue"))
        val fit = syntheticHeartRateFit()
        val saved = queue.saveAndEnqueue(fit)
        val transactionStarted = CountDownLatch(1)
        val allowFitCommit = CountDownLatch(1)
        val liveAttemptBusy = CountDownLatch(1)
        val importWorker = Executors.newSingleThreadExecutor()
        val liveWorker = Executors.newSingleThreadExecutor()
        val liveQueue = BoundedLiveWriteQueue(executor = liveWorker, capacity = 4)
        try {
            val fitTransactionStartedNs = AtomicLong(0L)
            val fitImportFinishedNs = AtomicLong(0L)
            val import = importWorker.submit<FitImportQueue.Job> {
                val result = queue.process(saved.sha256) { original ->
                    CirqaDatabase(context).use { database ->
                        database.fitCommitAfterFirstWriteTestHook = { transactionDb ->
                            check(transactionDb.inTransaction()) { "FIT transaction must be active after its first SQL write" }
                            fitTransactionStartedNs.set(System.nanoTime())
                            transactionStarted.countDown()
                            check(allowFitCommit.await(10, TimeUnit.SECONDS)) {
                                "Timed out waiting to release actual FIT write transaction"
                            }
                        }
                        checkNotNull(CirqaFitBackfill.importVerifiedFile(
                            original,
                            database,
                            "live-during-fit-transaction-test"
                        ))
                    }
                }
                fitImportFinishedNs.set(System.nanoTime())
                result
            }

            assertTrue("FIT must reach its actual SQLite write transaction",
                transactionStarted.await(10, TimeUnit.SECONDS))
            assertFalse("FIT transaction should remain open while live persistence competes", import.isDone)

            val liveLog = CirqaLocalLog(context).also {
                it.onSqliteBusyForTest = { liveAttemptBusy.countDown() }
            }
            val appendMetrics = CopyOnWriteArrayList<CirqaAppendMetrics>()
            val queueWaitSamplesNs = CopyOnWriteArrayList<Long>()
            val endToEndSamplesNs = CopyOnWriteArrayList<Long>()
            val liveOutcomes = CopyOnWriteArrayList<LiveWriteOutcome>()
            liveLog.onAppendMetrics = { appendMetrics.add(it) }
            val liveFinished = CountDownLatch(4)
            fun submitReading(bpm: Int): BoundedLiveWriteQueue.SubmitResult {
                val admittedAtNs = System.nanoTime()
                return liveQueue.submit(
                    onComplete = {
                        endToEndSamplesNs.add(System.nanoTime() - admittedAtNs)
                        liveFinished.countDown()
                    }
                ) {
                    queueWaitSamplesNs.add(System.nanoTime() - admittedAtNs)
                    val outcome = if (liveLog.append("reading", mapOf("service" to 6, "bpm" to bpm))) {
                        LiveWriteOutcome.PERSISTED
                    } else {
                        LiveWriteOutcome.NOT_PERSISTED
                    }
                    liveOutcomes.add(outcome)
                    outcome
                }
            }
            assertTrue("first live write should be admitted", submitReading(72).accepted)
            // Admit the rest of the bounded burst while the FIT transaction is still held,
            // rather than waiting for the first SQLite BUSY signal first. This makes the
            // queue-wait/oldest-age samples cover the full lock interval.
            val queued = (73..75).map(::submitReading)
            assertTrue("three waiting live events should fit the bounded active-plus-waiting capacity",
                queued.all { it.accepted })
            val overloaded = submitReading(76)
            assertFalse("bounded live writer must visibly reject beyond its active-plus-waiting capacity",
                overloaded.accepted)
            assertEquals(1L, overloaded.rejectedCount)

            assertTrue("Live SQL must observe the real competing SQLite writer lock",
                liveAttemptBusy.await(10, TimeUnit.SECONDS))
            assertFalse("FIT transaction must still be held when live receives SQLITE_BUSY", import.isDone)

            Thread.sleep(50L)
            val contendedSnapshot = liveQueue.snapshot()
            assertEquals("active and waiting admitted writes occupy the configured bound", 4, contendedSnapshot.inFlight)
            assertEquals(4, contendedSnapshot.peakInFlight)
            assertTrue("oldest accepted live write age is observable during the held FIT lock",
                (contendedSnapshot.oldestAgeMs ?: -1L) >= 50L)
            val fitReleaseAtNs = System.nanoTime()
            allowFitCommit.countDown()
            assertTrue("live writer did not finish its bounded busy retry", liveFinished.await(10, TimeUnit.SECONDS))
            val fitResult = import.get(10, TimeUnit.SECONDS)
            val fitFinishedAtNs = fitImportFinishedNs.get()
            assertEquals(FitImportQueue.State.COMPLETE, fitResult.state)
            liveQueue.shutdown()
            assertTrue("queue executor did not drain", liveWorker.awaitTermination(10, TimeUnit.SECONDS))
            assertEquals(List(4) { LiveWriteOutcome.PERSISTED }, liveOutcomes.toList())
            assertEquals(4, appendMetrics.size)
            assertTrue("real SQLite retry count is measured", appendMetrics.sumOf { it.busyRetries } >= 1)
            assertTrue("real SQLite retry wait is separated from append duration",
                appendMetrics.sumOf { it.busyRetryWaitNs } >= TimeUnit.MILLISECONDS.toNanos(200))
            assertTrue("time inside actual SQLite calls is recorded", appendMetrics.all { it.sqliteCallNs > 0L })
            assertTrue("append duration includes SQLite and retry wait",
                appendMetrics.all { it.elapsedNs >= it.busyRetryWaitNs + it.sqliteCallNs })
            val drainedSnapshot = liveQueue.snapshot()
            assertEquals(4L, drainedSnapshot.persisted)
            assertEquals(4L, drainedSnapshot.finished)
            assertEquals(0L, drainedSnapshot.failed)
            assertEquals(1L, liveQueue.snapshot().rejected)
            assertEquals(0, liveQueue.snapshot().inFlight)

            fun percentile(values: List<Long>, fraction: Double): Long {
                val sorted = values.sorted()
                return sorted[(kotlin.math.ceil(fraction * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)]
            }
            fun ms(ns: Long): String = "%.3f".format(java.util.Locale.ROOT, ns / 1_000_000.0)
            val queueWaitP50Ns = percentile(queueWaitSamplesNs, 0.50)
            val queueWaitP95Ns = percentile(queueWaitSamplesNs, 0.95)
            val taskLatencyP50Ns = percentile(endToEndSamplesNs, 0.50)
            val taskLatencyP95Ns = percentile(endToEndSamplesNs, 0.95)
            val appendLatency = appendMetrics.map { it.elapsedNs }
            val sqliteCalls = appendMetrics.map { it.sqliteCallNs }
            val busyWaits = appendMetrics.map { it.busyRetryWaitNs }
            Log.i("LiveFitContentionBenchmark",
                "samples=4 sqliteBusyAppendSamples=${appendMetrics.count { it.busyRetries > 0 }} " +
                    "fitLockHeldMs=${ms(fitReleaseAtNs - fitTransactionStartedNs.get())} " +
                    "fitCompletionAfterReleaseMs=${ms(fitFinishedAtNs - fitReleaseAtNs)} " +
                    "queuePeak=${contendedSnapshot.peakInFlight} queueOldestAgeAtReleaseMs=${contendedSnapshot.oldestAgeMs} " +
                    "queueWaitMs[p50,p95,max]=[${ms(queueWaitP50Ns)},${ms(queueWaitP95Ns)},${ms(queueWaitSamplesNs.maxOrNull() ?: 0L)}] " +
                    "appendMs[p50,p95,max]=[${ms(percentile(appendLatency, 0.50))},${ms(percentile(appendLatency, 0.95))},${ms(appendLatency.maxOrNull() ?: 0L)}] " +
                    "sqliteCallMs[p50,p95,max]=[${ms(percentile(sqliteCalls, 0.50))},${ms(percentile(sqliteCalls, 0.95))},${ms(sqliteCalls.maxOrNull() ?: 0L)}] " +
                    "busyWaitMs[p50,p95,max]=[${ms(percentile(busyWaits, 0.50))},${ms(percentile(busyWaits, 0.95))},${ms(busyWaits.maxOrNull() ?: 0L)}] " +
                    "admissionToPersistMs[p50,p95,max]=[${ms(taskLatencyP50Ns)},${ms(taskLatencyP95Ns)},${ms(endToEndSamplesNs.maxOrNull() ?: 0L)}] " +
                    "persisted=${drainedSnapshot.persisted} rejected=${drainedSnapshot.rejected} failed=${drainedSnapshot.failed}")

            CirqaDatabase(context).use { database ->
                assertEquals("every accepted live retry must persist exactly once", 4L, database.eventCount())
                assertEquals(1, database.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ).size)
                assertEquals(1, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations", null
                ).use { it.moveToFirst(); it.getInt(0) })
                assertEquals("ok", database.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }
            assertTrue("Verified FIT original must remain available", File(originals, "${saved.sha256}.fit").isFile)
        } finally {
            allowFitCommit.countDown()
            liveQueue.shutdown()
            importWorker.shutdown()
            if (!importWorker.awaitTermination(10, TimeUnit.SECONDS)) importWorker.shutdownNow()
            if (!liveWorker.awaitTermination(10, TimeUnit.SECONDS)) liveWorker.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test fun diagnoseBusyTimeoutAndReadPathWriters() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diag-contention-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use {
                it.ensureHistoricalStoreCopied()
                UnifiedMeasurements(it.writableDatabase).ensureSchema()
            }
            val path = context.getDatabasePath("cirqa_measurements.db").absolutePath

            // 1) Measure actual SQLite busy timeout + bounded retry failure path while a real writer holds the lock.
            val holder = CirqaDatabase(context)
            val hdb = holder.writableDatabase
            hdb.beginTransaction()
            hdb.execSQL("""INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                VALUES('diag-holder', '2026-12-24T09:51:00Z', '2026-12-24T09:51:00.000000000Z', 'reading', 6, '{}')""")
            val log = CirqaLocalLog(CirqaDatabaseEventLineStore(context))
            val busySeen = CountDownLatch(1)
            val firstBusyNs = AtomicLong(0)
            val retryStartNs = AtomicLong(0)
            log.onSqliteBusyForTest = {
                if (firstBusyNs.get() == 0L) {
                    firstBusyNs.set(System.nanoTime())
                    busySeen.countDown()
                }
            }
            val finished = CountDownLatch(1)
            val outcome = AtomicBoolean(false)
            val worker = Executors.newSingleThreadExecutor()
            retryStartNs.set(System.nanoTime())
            worker.submit {
                outcome.set(log.append("reading", mapOf("service" to 6, "bpm" to 71)))
                finished.countDown()
            }
            assertTrue("first real BUSY should occur", busySeen.await(15, TimeUnit.SECONDS))
            val firstBusyMs = (firstBusyNs.get() - retryStartNs.get()) / 1_000_000.0
            // Typical read paths while the writer transaction is held.
            val repoStart = System.nanoTime()
            val repoFailure = try {
                HistoricalObservationRepository(context).read(HistoricalObservationQuery(
                    java.time.Instant.ofEpochMilli(0), java.time.Instant.ofEpochMilli(1_000_000L), limit = 10
                ))
                "none"
            } catch (e: Exception) { e.javaClass.simpleName + ":" + e.message }
            val repoMs = (System.nanoTime() - repoStart) / 1_000_000.0
            val unifiedStart = System.nanoTime()
            val unifiedResult = try {
                CirqaDatabase(context).use { helper ->
                    UnifiedMeasurements(helper.writableDatabase).refreshForRead().toString()
                }
            } catch (e: Exception) { e.javaClass.simpleName + ":" + e.message }
            val unifiedMs = (System.nanoTime() - unifiedStart) / 1_000_000.0
            val repoLatestStart = System.nanoTime()
            val repoLatestResult = try {
                HistoricalObservationRepository(context).latest(
                    LatestHistoricalObservationQuery("heart_rate")
                )?.sampleId ?: "null"
            } catch (e: Exception) { e.javaClass.simpleName + ":" + e.message }
            val repoLatestMs = (System.nanoTime() - repoLatestStart) / 1_000_000.0
            // Release the lock after a short delay; append should retry and persist.
            allowNow(hdb)
            assertTrue("append should finish", finished.await(20, TimeUnit.SECONDS))
            val appendMs = (System.nanoTime() - retryStartNs.get()) / 1_000_000.0
            val metrics = java.util.concurrent.CopyOnWriteArrayList<CirqaAppendMetrics>()
            // Log results
            Log.i("ContentionDiag", "busyTimeoutFirstMs=$firstBusyMs appendOutcome=${outcome.get()} appendMs=$appendMs " +
                "repoFailure=$repoFailure repoMs=$repoMs repoLatest=$repoLatestResult repoLatestMs=$repoLatestMs " +
                "unifiedResult=$unifiedResult unifiedMs=$unifiedMs")
            holder.close()
            worker.shutdownNow()

            // 2) Missing S2 generic table migration during held raw writer lock.
            val ctx2 = isolatedContext(base, Files.createTempDirectory(base.cacheDir.toPath(), "diag-missing-generic-").toFile())
            try {
                CirqaDatabase(ctx2).use { it.ensureHistoricalStoreCopied() }
                val dbPath2 = ctx2.getDatabasePath("cirqa_measurements.db").absolutePath
                SQLiteDatabase.openDatabase(dbPath2, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
                    raw.execSQL("DROP TABLE IF EXISTS generic_observation_provenance")
                }
                val rawWriter = SQLiteDatabase.openDatabase(dbPath2, null, SQLiteDatabase.OPEN_READWRITE)
                rawWriter.beginTransaction()
                rawWriter.execSQL("""INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                    VALUES('diag-raw-holder', '2026-12-24T09:51:00Z', '2026-12-24T09:51:00.000000000Z', 'reading', 6, '{}')""")
                var openResult = "none"
                val openStart = System.nanoTime()
                val openLog = CirqaLocalLog(CirqaDatabaseEventLineStore(ctx2))
                val openOutcome = openLog.append("reading", mapOf("service" to 6, "bpm" to 72))
                val openMs = (System.nanoTime() - openStart) / 1_000_000.0
                Log.i("ContentionDiag", "missingGenericAppendOutcome=$openOutcome openMs=$openMs failure=${openLog.lastFailureCode}")
                rawWriter.endTransaction()
                rawWriter.close()
                val after = CirqaDatabase(ctx2).use { db ->
                    db.readableDatabase.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null)
                        .use { it.moveToFirst() }
                }
                Log.i("ContentionDiag", "genericTableExistsAfterRelease=$after")
            } finally {
                ctx2.filesDir.parentFile?.deleteRecursively()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun diagnoseMixedLoadContention() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diag-mix-").toFile()
        val context = isolatedContext(base, root)
        val now = java.time.Instant.parse("2026-12-24T10:00:00Z")
        val nowMs = now.toEpochMilli()
        try {
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                db.beginTransaction()
                try {
                    val event = """{"schema":1,"type":"reading","received_at_utc":"2026-12-24T09:59:00Z","service":6,"bpm":70}"""
                    val insert = db.compileStatement("""INSERT OR IGNORE INTO events
                        (line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                        VALUES(?, ?, ?, 'reading', 6, ?)""")
                    val hash = java.security.MessageDigest.getInstance("SHA-256")
                    for (i in 0 until 3000) {
                        val line = event.replace("09:59:00Z", "09:${(i / 60) % 60}:${i % 60}Z")
                        val digest = hash.digest((line + i).toByteArray()).joinToString("") { "%02x".format(it) }
                        insert.clearBindings()
                        insert.bindString(1, digest)
                        insert.bindString(2, "2026-12-24T09:${(i / 60) % 60}:${i % 60}Z")
                        insert.bindString(3, "2026-12-24T09:${(i / 60) % 60}:${i % 60}.000000000Z")
                        insert.bindString(4, line)
                        insert.executeInsert()
                    }
                    val obs = db.compileStatement("""INSERT INTO observations
                        (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                        VALUES('band', 'heart_rate', ?, ?, 'bpm', ?, ?)""")
                    for (i in 0 until 3000) {
                        obs.clearBindings(); obs.bindLong(1, nowMs - 86_400_000L + i * 1000L); obs.bindDouble(2, 60.0 + i % 30)
                        obs.bindString(3, "obs-$i"); obs.bindLong(4, nowMs - 86_400_000L + i * 1000L)
                        obs.executeInsert()
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                UnifiedMeasurements(db).refresh()
            }
            val liveLog = CirqaLocalLog(CirqaDatabaseEventLineStore(context))
            val liveMetrics = java.util.concurrent.CopyOnWriteArrayList<CirqaAppendMetrics>()
            liveLog.onAppendMetrics = { liveMetrics.add(it) }
            val liveQueue = BoundedLiveWriteQueue(executor = Executors.newSingleThreadExecutor(), capacity = 64)
            val accepted = AtomicLong(0)
            val persisted = AtomicLong(0)
            val rejected = AtomicLong(0)
            val readerFailures = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val maintenanceFailures = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val stop = AtomicBoolean(false)
            val reader = Executors.newFixedThreadPool(4)
            val maint = Executors.newSingleThreadExecutor()
            val readerTasks = listOf<() -> Unit>(
                { CirqaDashboardReader(context).read(now) },
                { CirqaHistoryReader(context).read(HistoryRange.DAY, now) },
                { DatabaseSleepStageReadPort(context).read(SleepStageReadRequest(nowMs - 86_400_000L, nowMs + 1)) },
                { DatabaseTrendCardReadPort(context).read(TrendCardReadRequest(
                    now.minusSeconds(7L * 86400L), now.atZone(java.time.ZoneId.systemDefault()).toLocalDate().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant(),
                    now.atZone(java.time.ZoneId.systemDefault()).toLocalDate().plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant(),
                    nowMs - 7L * 86400_000L, nowMs + 1)) },
                { HistoricalObservationRepository(context).latest(LatestHistoricalObservationQuery("heart_rate")) },
                { HistoricalObservationRepository(context).read(HistoricalObservationQuery(now.minusSeconds(3600), now.plusSeconds(1), limit = 100)) }
            )
            repeat(4) { idx ->
                reader.submit {
                    var i = idx
                    while (!stop.get()) {
                        try { readerTasks[i % readerTasks.size]() } catch (e: Exception) { readerFailures += "${e.javaClass.simpleName}:${e.message}" }
                        i++
                    }
                }
            }
            val maintFuture = maint.submit {
                for (step in 0 until 3) {
                    if (stop.get()) break
                    try { DatabaseBackup.write(context, java.io.ByteArrayOutputStream()) }
                    catch (e: Exception) { maintenanceFailures += "backup:${e.javaClass.simpleName}:${e.message}" }
                    try { CirqaDatabase(context).use { db -> UnifiedMeasurements(db.writableDatabase).refresh() } }
                    catch (e: Exception) { maintenanceFailures += "refresh:${e.javaClass.simpleName}:${e.message}" }
                    try { CirqaDatabase(context).use { db ->
                        FineObservationRollups.refreshRecent(db.writableDatabase, java.time.ZoneId.systemDefault(), System.currentTimeMillis(), AggregationPreferences.read(context))
                    } } catch (e: Exception) { maintenanceFailures += "fine:${e.javaClass.simpleName}:${e.message}" }
                    try { CirqaDatabase(context).use { db ->
                        val prefs = AggregationPreferences.read(context)
                        LiveRollups.update(db.writableDatabase, java.time.ZoneId.systemDefault(), System.currentTimeMillis(), prefs.enabledCoarseHours(), prefs.coarseKeepMs())
                    } } catch (e: Exception) { maintenanceFailures += "liverollup:${e.javaClass.simpleName}:${e.message}" }
                    try { CirqaDatabase(context).use { db ->
                        val prefs = AggregationPreferences.read(context)
                        ObservationRollups.update(db.writableDatabase, java.time.ZoneId.systemDefault(), System.currentTimeMillis(), prefs.enabledCoarseHours(), prefs.coarseKeepMs())
                    } } catch (e: Exception) { maintenanceFailures += "obsrollup:${e.javaClass.simpleName}:${e.message}" }
                }
            }
            val liveDone = CountDownLatch(1)
            val liveStart = System.nanoTime()
            // Submit 100 readings every 50 ms while readers and maintenance run.
            val liveThread = Thread {
                try {
                    for (i in 0 until 100) {
                        val submitted = liveQueue.submit { if (liveLog.append("reading", mapOf("service" to 6, "bpm" to 75 + i % 5))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED }
                        if (submitted.accepted) accepted.incrementAndGet() else rejected.incrementAndGet()
                        Thread.sleep(50)
                    }
                    liveQueue.shutdown()
                } finally { liveDone.countDown() }
            }
            liveThread.start()
            assertTrue(liveDone.await(30, TimeUnit.SECONDS))
            Thread.sleep(500)
            stop.set(true)
            maintFuture.get(60, TimeUnit.SECONDS)
            reader.shutdownNow(); maint.shutdownNow()
            reader.awaitTermination(10, TimeUnit.SECONDS); maint.awaitTermination(10, TimeUnit.SECONDS)
            val snap = liveQueue.snapshot()
            val elapsedMs = (System.nanoTime() - liveStart) / 1_000_000.0
            Log.i("ContentionDiag", "mix accepted=${accepted.get()} rejected=${rejected.get()} persisted=${snap.persisted} failed=${snap.failed} " +
                "busyRetries=${liveMetrics.sumOf { it.busyRetries }} maxAppendMs=${liveMetrics.maxOfOrNull { it.elapsedNs }?.let { it / 1_000_000.0 }} " +
                "maxBusyWaitMs=${liveMetrics.maxOfOrNull { it.busyRetryWaitNs }?.let { it / 1_000_000.0 }} elapsedMs=$elapsedMs " +
                "readerFailures=${readerFailures.size}:${readerFailures.take(4)} maintenanceFailures=${maintenanceFailures.size}:${maintenanceFailures.take(4)}")
            liveLog.onAppendMetrics = null
        } finally { root.deleteRecursively() }
    }

    @Test fun diagnoseRefreshBacklogWhileLiveRecords() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diag-refresh-mix-").toFile()
        val context = isolatedContext(base, root)
        try {
            val count = 50_000
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                db.beginTransaction()
                try {
                    val insert = db.compileStatement("""INSERT INTO events
                        (line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                        VALUES(?, ?, ?, 'reading', 6, ?)""")
                    val baseMs = java.time.Instant.parse("2026-12-24T08:00:00Z").toEpochMilli()
                    val fmt = java.time.format.DateTimeFormatter.ISO_INSTANT
                    for (i in 0 until count) {
                        val ts = java.time.Instant.ofEpochMilli(baseMs + i * 1000L).toString()
                        val line = """{"schema":1,"type":"reading","received_at_utc":"$ts","service":6,"bpm":${60 + i % 40}}"""
                        insert.clearBindings(); insert.bindString(1, "diag-$i"); insert.bindString(2, ts); insert.bindString(3, ts); insert.bindString(4, line)
                        insert.executeInsert()
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            val liveLog = CirqaLocalLog(CirqaDatabaseEventLineStore(context))
            val liveMetrics = java.util.concurrent.CopyOnWriteArrayList<CirqaAppendMetrics>()
            liveLog.onAppendMetrics = { liveMetrics.add(it) }
            val liveQueue = BoundedLiveWriteQueue(executor = Executors.newSingleThreadExecutor(), capacity = 64)
            val accepted = AtomicLong(0); val rejected = AtomicLong(0)
            val refreshError = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val refreshStart = CountDownLatch(1)
            val refreshDone = CountDownLatch(1)
            val refreshTimes = AtomicLong(0)
            val refreshThread = Thread {
                try {
                    refreshStart.await()
                    val t0 = System.nanoTime()
                    CirqaDatabase(context).use { db ->
                        UnifiedMeasurements(db.writableDatabase).refresh()
                    }
                    refreshTimes.set(System.nanoTime() - t0)
                } catch (e: Exception) { refreshError.set("${e.javaClass.simpleName}:${e.message}") }
                finally { refreshDone.countDown() }
            }
            refreshThread.start()
            val liveThread = Thread {
                for (i in 0 until 120) {
                    val r = liveQueue.submit { if (liveLog.append("reading", mapOf("service" to 6, "bpm" to 75))) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED }
                    if (r.accepted) accepted.incrementAndGet() else rejected.incrementAndGet()
                    if (i == 5) refreshStart.countDown()
                    Thread.sleep(50)
                }
                liveQueue.shutdown()
            }
            liveThread.start()
            assertTrue(refreshDone.await(30, TimeUnit.SECONDS))
            liveThread.join(30_000)
            liveQueue.shutdown()
            Thread.sleep(300)
            val snap = liveQueue.snapshot()
            Log.i("ContentionDiag", "refreshMix accepted=${accepted.get()} rejected=${rejected.get()} persisted=${snap.persisted} failed=${snap.failed} " +
                "busyRetries=${liveMetrics.sumOf { it.busyRetries }} maxAppendMs=${liveMetrics.maxOfOrNull { it.elapsedNs }?.let { it / 1_000_000.0 }} " +
                "refreshMs=${refreshTimes.get() / 1_000_000.0} refreshError=${refreshError.get()} " +
                "busySamples=${liveMetrics.count { it.busyRetries > 0 }}")
            liveLog.onAppendMetrics = null
        } finally { root.deleteRecursively() }
    }

    private fun allowNow(db: SQLiteDatabase) {
        if (db.inTransaction()) db.endTransaction()
    }

    private fun syntheticHeartRateFit(): ByteArray {
        val data = byteArrayOf(
            0x40, 0, 0, 20, 0, 2,
            253.toByte(), 4, 0x86.toByte(),
            3, 1, 2,
            0
        ) + byteArrayOf(0x10, 0x27, 0, 0x10, 72)
        val file = ByteArray(14 + data.size + 2)
        file[0] = 14
        file[1] = 0x20
        file[2] = 0x64
        file[4] = data.size.toByte()
        file[5] = (data.size ushr 8).toByte()
        ".FIT".toByteArray().copyInto(file, 8)
        val headerCrc = FitFileHeader.crc16(file, 0, 12)
        file[12] = headerCrc.toByte()
        file[13] = (headerCrc ushr 8).toByte()
        data.copyInto(file, 14)
        val crc = FitFileHeader.crc16(file, 0, file.size - 2)
        file[file.size - 2] = crc.toByte()
        file[file.size - 1] = (crc ushr 8).toByte()
        return file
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
            errorHandler: android.database.DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}

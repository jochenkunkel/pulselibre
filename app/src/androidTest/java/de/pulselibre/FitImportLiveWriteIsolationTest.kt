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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test fun liveEventsWaitForCoordinatedFitWriteTransactionWithoutBusyRetriesOrDuplication() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-live-write-coordinated-").toFile()
        val context = isolatedContext(base, root)
        val originals = File(root, "verified_fit")
        val queue = FitImportQueue(originals, File(root, "fit_import_queue"))
        val fit = syntheticHeartRateFit()
        val saved = queue.saveAndEnqueue(fit)
        val transactionStarted = CountDownLatch(1)
        val allowFitCommit = CountDownLatch(1)
        val liveAtGate = CountDownLatch(1)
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
            assertFalse("FIT transaction should remain open while live persistence waits", import.isDone)

            val liveLog = CirqaLocalLog(CirqaDatabaseEventLineStore(context))
            val liveBusyCount = AtomicLong(0)
            liveLog.onSqliteBusyForTest = { liveBusyCount.incrementAndGet() }
            val appendMetrics = CopyOnWriteArrayList<CirqaAppendMetrics>()
            val queueWaitSamplesNs = CopyOnWriteArrayList<Long>()
            val endToEndSamplesNs = CopyOnWriteArrayList<Long>()
            val liveOutcomes = CopyOnWriteArrayList<LiveWriteOutcome>()
            liveLog.onAppendMetrics = { appendMetrics.add(it) }
            CirqaDatabaseEventLineStore.beforeInsertForTest = { if (liveAtGate.count > 0) liveAtGate.countDown() }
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
            val queued = (73..75).map(::submitReading)
            assertTrue("three waiting live events should fit the bounded active-plus-waiting capacity",
                queued.all { it.accepted })
            val overloaded = submitReading(76)
            assertFalse("bounded live writer must visibly reject beyond its active-plus-waiting capacity",
                overloaded.accepted)
            assertEquals(1L, overloaded.rejectedCount)

            assertTrue("live writer must reach the coordinated write boundary while FIT holds the transaction",
                liveAtGate.await(10, TimeUnit.SECONDS))
            Thread.sleep(300L)
            val contendedSnapshot = liveQueue.snapshot()
            assertEquals("active and waiting admitted writes occupy the configured bound", 4, contendedSnapshot.inFlight)
            assertEquals(4, contendedSnapshot.peakInFlight)
            assertTrue("oldest accepted live write age is observable while waiting for the bulk transaction",
                (contendedSnapshot.oldestAgeMs ?: -1L) >= 250L)
            assertEquals("coordinated in-process write must not consume SQLite busy retries", 0L, liveBusyCount.get())
            val fitReleaseAtNs = System.nanoTime()
            allowFitCommit.countDown()
            assertTrue("live writer did not finish after coordinated FIT release", liveFinished.await(10, TimeUnit.SECONDS))
            val fitResult = import.get(10, TimeUnit.SECONDS)
            val fitFinishedAtNs = fitImportFinishedNs.get()
            assertEquals(FitImportQueue.State.COMPLETE, fitResult.state)
            liveQueue.shutdown()
            assertTrue("queue executor did not drain", liveWorker.awaitTermination(10, TimeUnit.SECONDS))
            assertEquals(List(4) { LiveWriteOutcome.PERSISTED }, liveOutcomes.toList())
            assertEquals(4, appendMetrics.size)
            assertEquals("no SQLite busy exception during coordinated contention",
                0L, appendMetrics.sumOf { it.busyRetries.toLong() })
            assertEquals("no SQLite busy callback during coordinated contention", 0L, liveBusyCount.get())
            assertTrue("live append measured the coordination wait",
                appendMetrics.maxOf { it.elapsedNs } >= TimeUnit.MILLISECONDS.toNanos(250))
            assertTrue("time inside actual SQLite calls is recorded", appendMetrics.all { it.sqliteCallNs > 0L })
            val drainedSnapshot = liveQueue.snapshot()
            assertEquals(4L, drainedSnapshot.persisted)
            assertEquals(4L, drainedSnapshot.finished)
            assertEquals(0L, drainedSnapshot.failed)
            assertEquals(1L, liveQueue.snapshot().rejected)
            assertEquals(0, liveQueue.snapshot().inFlight)

            assertEquals(4L, CirqaDatabase(context).use { it.eventCount() })
            assertEquals(1, CirqaDatabase(context).use {
                it.fitSourcesWithActiveGeneration(
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION
                ).size
            })
            assertEquals("ok", CirqaDatabase(context).use { database ->
                database.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                }
            })
            assertTrue("Verified FIT original must remain available", File(originals, "${saved.sha256}.fit").isFile)
        } finally {
            CirqaDatabaseEventLineStore.beforeInsertForTest = null
            allowFitCommit.countDown()
            liveQueue.shutdown()
            importWorker.shutdown()
            if (!importWorker.awaitTermination(10, TimeUnit.SECONDS)) importWorker.shutdownNow()
            if (!liveWorker.awaitTermination(10, TimeUnit.SECONDS)) liveWorker.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test fun liveEventRetriesAfterRealUncoordinatedSqliteBusyWithoutDuplication() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "raw-sqlite-busy-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val path = context.getDatabasePath("cirqa_measurements.db").absolutePath
            val rawWriter = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
            try {
                rawWriter.beginTransaction()
                rawWriter.execSQL(
                    """INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                       VALUES('raw-holder', '2026-12-24T09:51:00Z', '2026-12-24T09:51:00.000000000Z', 'reading', 6, '{}')"""
                )
                val phases = RecorderWritePhaseTracker()
                val liveLog = CirqaLocalLog(CirqaDatabaseEventLineStore(context, phases), phases)
                val busySeen = CountDownLatch(1)
                val busyCount = AtomicLong(0)
                val phaseAtBusy = java.util.concurrent.atomic.AtomicReference<RecorderWritePhaseSnapshot?>()
                liveLog.onSqliteBusyForTest = {
                    busyCount.incrementAndGet()
                    phaseAtBusy.set(phases.snapshot())
                    busySeen.countDown()
                }
                val metrics = CopyOnWriteArrayList<CirqaAppendMetrics>()
                liveLog.onAppendMetrics = { metrics.add(it) }
                val worker = Executors.newSingleThreadExecutor()
                val outcome = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
                val startedNs = AtomicLong(0)
                startedNs.set(System.nanoTime())
                val finished = CountDownLatch(1)
                worker.submit {
                    outcome.set(liveLog.append("reading", mapOf("service" to 6, "bpm" to 71)))
                    finished.countDown()
                }
                assertTrue("an uncoordinated raw writer must trigger the bounded SQLite busy path",
                    busySeen.await(10, TimeUnit.SECONDS))
                assertEquals("first attempt uses the real SQLite busy timeout", 1L, busyCount.get())
                assertEquals("real SQLite lock is distinct from coordinated gate wait",
                    RecorderWritePhase.SQLITE_BUSY_RETRY, phaseAtBusy.get()?.current)
                rawWriter.endTransaction() // release the raw writer; the retry must persist the accepted reading
                assertTrue("live append should retry and persist", finished.await(10, TimeUnit.SECONDS))
                assertTrue(outcome.get() == true)
                worker.shutdownNow()
                assertEquals(1, metrics.size)
                assertTrue("real SQLite busy retries are counted", metrics.single().busyRetries >= 1)
                assertEquals("real SQLite retry wait is recorded", 1L, busyCount.get())
                CirqaDatabase(context).use { database ->
                    assertEquals(1L, database.eventCount())
                    assertEquals(71, database.readingLines().single().let { org.json.JSONObject(it).getInt("bpm") })
                }
            } finally {
                if (rawWriter.inTransaction()) rawWriter.endTransaction()
                rawWriter.close()
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun recorderPhaseSnapshotNamesCoordinatedGateOwnerAndPersistsAfterRelease() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "recorder-gate-phase-").toFile()
        val context = isolatedContext(base, root)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread({
            CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.FIT_IMPORT) {
                held.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }, "test-fit-gate-holder")
        val phases = RecorderWritePhaseTracker()
        val lineStore = CirqaDatabaseEventLineStore(context, phases)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            holder.start()
            assertTrue("FIT fixture holds coordinated gate", held.await(5, TimeUnit.SECONDS))
            val log = CirqaLocalLog(lineStore, phases)
            val completed = CountDownLatch(1)
            val outcome = java.util.concurrent.atomic.AtomicReference<Boolean?>()
            val writer = Thread({
                outcome.set(log.append("reading", mapOf("service" to 6, "bpm" to 73)))
                completed.countDown()
            }, "test-recorder-gate-waiter")
            writer.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var waiting: RecorderWritePhaseSnapshot? = null
            while (System.nanoTime() < deadline) {
                val observed = phases.snapshot()
                if (observed.current == RecorderWritePhase.WRITE_GATE_WAIT) {
                    waiting = observed
                    break
                }
                Thread.sleep(5)
            }
            assertEquals("live path reports its actual blocking phase", RecorderWritePhase.WRITE_GATE_WAIT, waiting?.current)
            assertEquals("owner operation is identified without payload", CoordinatedWriteKind.FIT_IMPORT, waiting?.gateOwner)
            assertTrue("active phase age grows while the gate is held", (waiting?.activeMs ?: 0L) >= 1L)
            release.countDown()
            assertTrue("writer completes after gate release", completed.await(8, TimeUnit.SECONDS))
            assertEquals(true, outcome.get())
            val finished = phases.snapshot()
            assertEquals(RecorderWritePhase.IDLE, finished.current)
            assertTrue("completed gate wait is measured", (finished.durations[RecorderWritePhase.WRITE_GATE_WAIT]?.maxMs ?: 0L) >= 1L)
            assertEquals("accepted event independently exists exactly once", 1L,
                CirqaDatabase(context).use { it.eventCount() })
        } finally {
            release.countDown()
            holder.join(2_000)
            lineStore.close()
            root.deleteRecursively()
        }
    }

    @Test fun persistentUncoordinatedSqliteLockFailsClosedAfterBoundedRetriesWithoutFalsePersistence() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "raw-sqlite-persistent-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val path = context.getDatabasePath("cirqa_measurements.db").absolutePath
            val rawWriter = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
            try {
                rawWriter.beginTransaction()
                rawWriter.execSQL(
                    """INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                       VALUES('raw-persistent', '2026-12-24T09:51:00Z', '2026-12-24T09:51:00.000000000Z', 'reading', 6, '{}')"""
                )
                val liveLog = CirqaLocalLog(CirqaDatabaseEventLineStore(context))
                val busyCount = AtomicLong(0)
                liveLog.onSqliteBusyForTest = { busyCount.incrementAndGet() }
                val startedNs = System.nanoTime()
                val persisted = liveLog.append("reading", mapOf("service" to 6, "bpm" to 72))
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000.0
                assertFalse("a persistent raw lock must not be reported as persisted", persisted)
                assertEquals("sqlite_busy_exhausted", liveLog.lastFailureCode)
                assertEquals("all bounded retry attempts were used", 6L, busyCount.get())
                assertTrue("bounded retry budget must not return before trying all attempts", elapsedMs >= 15_000.0)
                rawWriter.endTransaction()
                CirqaDatabase(context).use { assertEquals("failed append must not persist a row", 0L, it.eventCount()) }
                val retry = liveLog.append("reading", mapOf("service" to 6, "bpm" to 72))
                assertTrue("next append after lock release persists exactly once", retry)
                CirqaDatabase(context).use { assertEquals(1L, it.eventCount()) }
            } finally {
                if (rawWriter.inTransaction()) rawWriter.endTransaction()
                rawWriter.close()
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun historicalRepositoryAndSteadyUnifiedRefreshRemainReadOnlyWhileWriterTransactionIsHeld() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "read-only-contention-").toFile()
        val context = isolatedContext(base, root)
        val holder = CirqaDatabase(context)
        val release = CountDownLatch(1)
        val locked = CountDownLatch(1)
        val holderThread = Thread {
            CirqaSqliteWriteGate.withWrite {
                val db = holder.writableDatabase
                db.beginTransaction()
                db.execSQL("""INSERT INTO live_device_metadata(field_key, value_text, unit, source, observed_at_ms, stored_at_ms)
                    VALUES('contention_probe', '1', NULL, 'test', 1, 1)""")
                locked.countDown()
                try { release.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                db.endTransaction()
            }
        }
        try {
            DatabaseCanonicalObservationStore(context).use { it.appendAtomic(listOf(
                CanonicalObservationRecord("read-only-device", "heart_rate", 1_000L, 70.0, "bpm", "read-only-sample", 1_100L)
            )) }
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                UnifiedMeasurements(db).refresh()
                ObservationRollups.ensureSchema(db)
                LiveRollups.ensureSchema(db)
                FineObservationRollups.ensureSchema(db)
                FineObservationRollups.ensureSchema(db, live = true)
                SleepPhaseRetention.ensureSchema(db)
                ActivityDataDeletion.ensureSchema(db)
            }
            holderThread.start()
            assertTrue("holder must acquire the coordinated SQLite write lock", locked.await(5, TimeUnit.SECONDS))
            val latestStart = System.nanoTime()
            val latest = HistoricalObservationRepository(context).latest(
                LatestHistoricalObservationQuery("heart_rate", deviceId = "read-only-device")
            )
            val latestMs = (System.nanoTime() - latestStart) / 1_000_000.0
            assertEquals("read-only-sample", latest?.sampleId)
            assertTrue("repository.latest must not wait for the writer lock, took $latestMs ms", latestMs < 2_000.0)
            val readStart = System.nanoTime()
            val page = HistoricalObservationRepository(context).read(
                HistoricalObservationQuery(java.time.Instant.ofEpochMilli(0), java.time.Instant.ofEpochMilli(5_000L), limit = 10)
            )
            val readMs = (System.nanoTime() - readStart) / 1_000_000.0
            assertEquals(listOf("read-only-sample"), page.observations.map { it.sampleId })
            assertTrue("repository.read must not wait for the writer lock, took $readMs ms", readMs < 2_000.0)
            val refreshStart = System.nanoTime()
            val refreshed = CirqaDatabase(context).use { helper ->
                UnifiedMeasurements(helper.writableDatabase).refreshForRead()
            }
            val refreshMs = (System.nanoTime() - refreshStart) / 1_000_000.0
            assertTrue("steady refresh for read must stay read-only, took $refreshMs ms", refreshed && refreshMs < 2_000.0)
            val rollupReadStart = System.nanoTime()
            val rollupEmpty = CirqaDatabase(context).use { helper ->
                val db = helper.readableDatabase
                ObservationRollups.ensureSchema(db)
                val displayed = ObservationRollups.forDisplay(db, 0L, 5_000L).isEmpty()
                val liveCutoff = LiveRollups.liveCutoff(db)
                val exported = ArrayList<String>()
                RollupBackup.export(db) { exported += it }
                displayed && liveCutoff == 0L && exported.isEmpty()
            }
            val rollupReadMs = (System.nanoTime() - rollupReadStart) / 1_000_000.0
            assertTrue("rollup/export read paths must not acquire a writer lock, took $rollupReadMs ms",
                rollupEmpty && rollupReadMs < 2_000.0)
            val historyStart = System.nanoTime()
            val history = CirqaHistoryReader(context).read(
                HistoryRange.DAY, java.time.Instant.ofEpochMilli(5_000L)
            )
            val historyMs = (System.nanoTime() - historyStart) / 1_000_000.0
            assertTrue("history read path must stay read-only while writer lock is held, took $historyMs ms",
                historyMs < 2_000.0)
        } finally {
            release.countDown()
            holderThread.join(10_000)
            holder.close()
            root.deleteRecursively()
        }
    }

    @Test fun repositoryReadStillMigratesMissingLegacyFitGeneration() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "legacy-generation-migration-").toFile()
        val context = isolatedContext(base, root)
        try {
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                val sha = "b".repeat(64)
                db.execSQL(
                    """INSERT INTO fit_sources(source_sha256, file_bytes, relative_path, validated_at_ms, decoder_version, profile_version)
                       VALUES(?, 10, ?, 500, 'dec-1', 'profile-1')""",
                    arrayOf(sha, "verified_fit/$sha.fit")
                )
            }
            HistoricalObservationRepository(context).count(
                HistoricalObservationCountQuery(java.time.Instant.EPOCH, java.time.Instant.ofEpochMilli(5_000L))
            )
            CirqaDatabase(context).use { database ->
                val db = database.readableDatabase
                db.rawQuery(
                    "SELECT COUNT(*) FROM fit_active_generations WHERE source_sha256 = ?",
                    arrayOf("b".repeat(64))
                ).use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }
                db.rawQuery(
                    "SELECT COUNT(*) FROM fit_decoder_generations WHERE source_sha256 = ?",
                    arrayOf("b".repeat(64))
                ).use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun genericTableMigrationWaitsForCoordinatedWriterAndPersistsFirstReading() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "s2-migration-contention-").toFile()
        val context = isolatedContext(base, root)
        val release = CountDownLatch(1)
        val locked = CountDownLatch(1)
        try {
            CirqaDatabase(context).use { it.ensureHistoricalStoreCopied() }
            val path = context.getDatabasePath("cirqa_measurements.db").absolutePath
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
                raw.execSQL("DROP TABLE IF EXISTS generic_observation_provenance")
            }
            val rawWriter = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE)
            val holderThread = Thread {
                CirqaSqliteWriteGate.withWrite {
                    rawWriter.beginTransaction()
                    rawWriter.execSQL("""INSERT INTO live_device_metadata(field_key, value_text, unit, source, observed_at_ms, stored_at_ms)
                        VALUES('migration_probe', '1', NULL, 'test', 1, 1)""")
                    locked.countDown()
                    try { release.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    rawWriter.endTransaction()
                }
            }
            holderThread.start()
            assertTrue(locked.await(5, TimeUnit.SECONDS))
            val liveLog = CirqaLocalLog(CirqaDatabaseEventLineStore(context))
            val metrics = CopyOnWriteArrayList<CirqaAppendMetrics>()
            liveLog.onAppendMetrics = { metrics.add(it) }
            val worker = Executors.newSingleThreadExecutor()
            val outcome = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
            val done = CountDownLatch(1)
            worker.submit {
                outcome.set(liveLog.append("reading", mapOf("service" to 6, "bpm" to 73)))
                done.countDown()
            }
            Thread.sleep(300L)
            assertFalse("first reading waits on coordinated writer before running onOpen migration", done.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue("first reading must persist after coordinated writer release", done.await(10, TimeUnit.SECONDS))
            assertTrue(outcome.get() == true)
            assertEquals("migration path must not consume SQLite busy retries", 0, metrics.single().busyRetries)
            holderThread.join(10_000)
            rawWriter.close()
            CirqaDatabase(context).use { database ->
                assertEquals(1L, database.eventCount())
                assertTrue(database.readableDatabase.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='generic_observation_provenance'", null
                ).use { it.moveToFirst() })
            }
            worker.shutdownNow()
        } finally {
            release.countDown()
            root.deleteRecursively()
        }
    }

    @Test fun extendedMixedLoadKeepsAcceptedLiveWritesWithoutDuplicatesOrSilentLoss() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "extended-mixed-load-").toFile()
        val context = isolatedContext(base, root)
        val now = java.time.Instant.now()
        val nowMs = now.toEpochMilli()
        try {
            CirqaDatabase(context).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                db.beginTransaction()
                try {
                    val insert = db.compileStatement("""INSERT INTO events
                        (line_sha256, received_at_utc, dashboard_time, kind, service, payload_json)
                        VALUES(?, ?, ?, 'reading', 6, ?)""")
                    for (i in 0 until 1200) {
                        val ts = java.time.Instant.ofEpochMilli(nowMs - (1200 - i) * 1000L).toString()
                        val line = """{"schema":1,"type":"reading","received_at_utc":"$ts","service":6,"bpm":${60 + i % 40}}"""
                        insert.clearBindings(); insert.bindString(1, "mix-seed-$i"); insert.bindString(2, ts); insert.bindString(3, ts); insert.bindString(4, line)
                        insert.executeInsert()
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                UnifiedMeasurements(db).refresh()
            }
            val liveLog = CirqaLocalLog(CirqaDatabaseEventLineStore(context))
            val liveMetrics = CopyOnWriteArrayList<CirqaAppendMetrics>()
            liveLog.onAppendMetrics = { liveMetrics.add(it) }
            val liveWorker = Executors.newSingleThreadExecutor()
            val liveQueue = BoundedLiveWriteQueue(executor = liveWorker, capacity = 64)
            val accepted = AtomicLong(0)
            val rejected = AtomicLong(0)
            val liveOutcomes = CopyOnWriteArrayList<LiveWriteOutcome>()
            val readerFailures = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val maintenanceFailures = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val stopReaders = AtomicBoolean(false)
            val readers = Executors.newFixedThreadPool(3)
            val maintenance = Executors.newSingleThreadExecutor()
            val readerOps = listOf<() -> Unit>(
                { CirqaDashboardReader(context).read(now) },
                { CirqaHistoryReader(context).read(HistoryRange.DAY, now) },
                { HistoricalObservationRepository(context).read(HistoricalObservationQuery(now.minusSeconds(3600), now.plusSeconds(1), limit = 50)) },
                { HistoricalObservationRepository(context).latest(LatestHistoricalObservationQuery("heart_rate")) }
            )
            repeat(3) { index ->
                readers.submit {
                    var i = index
                    while (!stopReaders.get()) {
                        try { readerOps[i % readerOps.size]() }
                        catch (_: InterruptedException) { Thread.currentThread().interrupt(); return@submit }
                        catch (_: java.util.concurrent.CancellationException) { return@submit }
                        catch (e: Exception) { readerFailures += "${e.javaClass.simpleName}:${e.message}" }
                        i++
                    }
                }
            }
            val maintenanceFuture = maintenance.submit {
                try {
                    CirqaDatabase(context).use { database ->
                        val db = database.writableDatabase
                        for (round in 0 until 3) {
                            CirqaSqliteWriteGate.withWrite {
                                db.beginTransaction()
                                try {
                                    db.execSQL("""INSERT OR REPLACE INTO live_device_metadata
                                        (field_key, value_text, unit, source, observed_at_ms, stored_at_ms)
                                        VALUES('mix_probe', 'x', NULL, 'test', ?, ?)""", arrayOf<Any>(round + 1L, round + 1L))
                                    Thread.sleep(350L)
                                    db.setTransactionSuccessful()
                                } finally {
                                    if (db.inTransaction()) db.endTransaction()
                                }
                            }
                            UnifiedMeasurements(db).refresh()
                            FineObservationRollups.refreshRecent(db, java.time.ZoneId.systemDefault(), System.currentTimeMillis(),
                                AggregationPreferences.read(context))
                            val prefs = AggregationPreferences.read(context)
                            LiveRollups.update(db, java.time.ZoneId.systemDefault(), System.currentTimeMillis(),
                                prefs.enabledCoarseHours(), prefs.coarseKeepMs())
                            ObservationRollups.update(db, java.time.ZoneId.systemDefault(), System.currentTimeMillis(),
                                prefs.enabledCoarseHours(), prefs.coarseKeepMs())
                        }
                    }
                    val backup = java.io.ByteArrayOutputStream()
                    val report = DatabaseBackup.write(context, backup)
                    if (report.events <= 0L || backup.size() <= 0) maintenanceFailures += "backup-empty"
                } catch (e: Exception) {
                    maintenanceFailures += "maintenance:${e.javaClass.simpleName}:${e.message}"
                }
            }
            val liveDone = CountDownLatch(1)
            val liveThread = Thread {
                try {
                    for (i in 0 until 100) {
                        val result = liveQueue.submit {
                            val ok = liveLog.append("reading", mapOf(
                                "service" to 6, "bpm" to 70 + (i % 10), "mixRun" to "wave13c-1341"
                            ))
                            val outcome = if (ok) LiveWriteOutcome.PERSISTED else LiveWriteOutcome.NOT_PERSISTED
                            liveOutcomes.add(outcome)
                            outcome
                        }
                        if (result.accepted) accepted.incrementAndGet() else rejected.incrementAndGet()
                        Thread.sleep(50L)
                    }
                    liveQueue.shutdown()
                } finally { liveDone.countDown() }
            }
            liveThread.start()
            assertTrue("live producer must finish", liveDone.await(25, TimeUnit.SECONDS))
            assertTrue("live writer queue must drain", liveWorker.awaitTermination(20, TimeUnit.SECONDS))
            maintenanceFuture.get(40, TimeUnit.SECONDS)
            stopReaders.set(true)
            readers.shutdownNow(); maintenance.shutdownNow()
            readers.awaitTermination(10, TimeUnit.SECONDS); maintenance.awaitTermination(10, TimeUnit.SECONDS)
            val snapshot = liveQueue.snapshot()
            assertEquals("all live submissions are accepted within the bounded queue", 100L, accepted.get())
            assertEquals("no queue rejection during mixed load", 0L, rejected.get())
            assertEquals("all accepted live writes persisted exactly once", 100L, snapshot.persisted)
            assertEquals("no failed live writes", 0L, snapshot.failed)
            assertEquals(List(100) { LiveWriteOutcome.PERSISTED }, liveOutcomes.toList())
            assertTrue("reader failures during mixed load: $readerFailures", readerFailures.isEmpty())
            assertTrue("maintenance failures during mixed load: $maintenanceFailures", maintenanceFailures.isEmpty())
            assertTrue("coordinated mixed load avoids SQLite busy retries: ${liveMetrics.sumOf { it.busyRetries }}",
                liveMetrics.sumOf { it.busyRetries } == 0)
            CirqaDatabase(context).use { database ->
                val mixed = database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM events WHERE kind='reading' AND payload_json LIKE '%\"mixRun\":\"wave13c-1341\"%'", null
                ).use { it.moveToFirst(); it.getInt(0) }
                assertEquals("each accepted mixed-load reading is stored exactly once", 100, mixed)
                assertEquals("ok", database.readableDatabase.rawQuery("PRAGMA quick_check", null).use {
                    it.moveToFirst(); it.getString(0)
                })
            }
        } finally { root.deleteRecursively() }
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

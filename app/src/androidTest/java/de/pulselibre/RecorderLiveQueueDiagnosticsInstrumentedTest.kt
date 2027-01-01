package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecorderLiveQueueDiagnosticsInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val prefs = context.getSharedPreferences(RecorderLiveQueueDiagnosticsStore.PREFS_NAME, 0)

    private fun snapshot() = BoundedLiveWriteQueue(capacity = 4).snapshot().copy(
        inFlight = 1,
        peakInFlight = 3,
        oldestAgeMs = 42,
        admissionAccepted = 7,
        finished = 5,
        persisted = 4,
        failed = 1,
        admissionRejected = 2,
        executorRejected = 1,
        maxTaskLatencyMs = 90,
        totalQueueWaitMs = 120,
        maxQueueWaitMs = 44,
        totalExecutionMs = 300,
        maxExecutionMs = 100,
        totalCallbackMs = 60,
        maxCallbackMs = 30,
        callbackFailures = 1,
        totalStoreCallMs = 240,
        maxStoreCallMs = 80,
        totalBusyRetryWaitMs = 75,
        maxBusyRetryWaitMs = 50,
        busyRetries = 2,
        activeTaskAgeMs = 42,
        activePhaseMs = 8,
        activeCallbackMs = null,
        activeStoreCallMs = 3,
    )

    private fun storePhases() = RecorderWritePhaseSnapshot(
        current = RecorderWritePhase.WRITE_GATE_WAIT,
        activeMs = 42,
        durations = mapOf(
            RecorderWritePhase.STORE_LOCK_WAIT to RecorderPhaseDuration(3, 18, 11),
            RecorderWritePhase.SQLITE_BUSY_BACKOFF to RecorderPhaseDuration(2, 500, 250),
        ),
        gateOwner = CoordinatedWriteKind.FIT_IMPORT,
        gateOwnerHistory = listOf(
            RecorderGateOwnerHistory(CoordinatedWriteKind.FIT_IMPORT, 2, 500, 300),
            RecorderGateOwnerHistory(null, 1, 40, 40),
        ),
        taskDiagnostics = RecorderTaskDiagnostics(
            completedTasks = 12,
            slowestTaskTotalMs = 3_100,
            slowestTaskPhasesMs = mapOf(
                RecorderWritePhase.WRITE_GATE_WAIT to 300,
                RecorderWritePhase.SQLITE_AUTOCOMMIT_INSERT to 2_550,
                RecorderWritePhase.SQLITE_BUSY_BACKOFF to 250,
            ),
            slowestTaskSqliteAttempts = 6,
            slowestTaskBusyBackoffs = 5,
            slowestTaskBusyBackoffMs = 1_250,
            slowestTaskGateWaitMs = 300,
            slowestTaskErrorCode = "sqlite_busy_exhausted",
            slowestTaskExhausted = true,
            maxSqliteAttemptsPerTask = 6,
            maxBusyBackoffsPerTask = 5,
            maxBusyBackoffWaitMs = 1_250,
            lastErrorCode = "sqlite_busy_exhausted",
            lastErrorExhausted = true,
            exhaustedTaskCount = 2,
            lastWaitCorrelation = RecorderWaitCorrelation(
                CoordinatedWriteKind.BACKUP,
                RecorderMaintenanceCorrelation.FIT_IMPORT,
                BackupProgress.Phase.SNAPSHOT,
                true,
            ),
            slowestTaskCorrelation = RecorderWaitCorrelation(
                CoordinatedWriteKind.BACKUP,
                RecorderMaintenanceCorrelation.FIT_IMPORT,
                BackupProgress.Phase.SNAPSHOT,
                true,
            ),
        ),
    )

    @Test fun collectorCapturesRecorderSnapshotBeforeSlowDatabaseReadAndRecorderOnlyPathStaysLight() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "recorder-collector-order-").toFile()
        val context = object : ContextWrapper(base) {
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) =
                base.getSharedPreferences("test-f1807-$name", mode)
        }
        val isolatedPrefs = context.getSharedPreferences(RecorderLiveQueueDiagnosticsStore.PREFS_NAME, 0)
        isolatedPrefs.edit().clear().commit()
        RecorderLiveQueueDiagnosticsStore.resetSamplerStatusForTest()
        try {
            val first = "raw-collector-order-a"
            val second = "raw-collector-order-b"
            RecorderLiveQueueDiagnosticsStore.begin(
                isolatedPrefs, first, snapshot().copy(inFlight = 1, peakInFlight = 2),
                storePhases(), generationStartedAtElapsedMs = 1_000L,
                nowMs = 2_000L, nowElapsedMs = 2_000L,
            )
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val result = AtomicReference<DiagnosticsSnapshot?>(null)
            val failure = AtomicReference<Throwable?>(null)
            val collector = Thread({
                try {
                    result.set(DiagnosticsCollector.collect(
                        context,
                        nowMs = 1_800_000_000_000L,
                        databaseReadTimeoutMs = 5_000L,
                        databaseRead = { _ ->
                            entered.countDown()
                            release.await(10, TimeUnit.SECONDS)
                            DatabaseDiagnosticsData(integrity = "ok")
                        },
                    ))
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }, "f18-07-collector-order")
            collector.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // Mutate the recorder diagnostics while the database read is still blocked. The export must already
            // have captured the earlier recorder snapshot together with the liveness sample (F18-07).
            RecorderLiveQueueDiagnosticsStore.begin(
                isolatedPrefs, second, snapshot().copy(inFlight = 7, peakInFlight = 9),
                storePhases(), generationStartedAtElapsedMs = 2_000L,
                nowMs = 3_000L, nowElapsedMs = 3_000L,
            )
            release.countDown()
            collector.join(5_000L)
            assertNull("collector thread failed: ${failure.get()}", failure.get())
            val snapshot = requireNotNull(result.get())
            val captured = requireNotNull(snapshot.recorderQueue)
            assertTrue("collector must capture recorder snapshot before slow database read: $captured",
                captured.contains("Queue=1, Peak=2"))
            assertFalse("later recorder mutation must not leak into earlier liveness sample: $captured",
                captured.contains("Queue=7, Peak=9"))

            val latest = DiagnosticsCollector.collectRecorderQueue(context, nowMs = 1_800_000_000_000L)
            assertNotNull(latest)
            assertTrue("recorder-only refresh reads the current snapshot", latest.contains("Queue=7, Peak=9"))
        } finally {
            RecorderLiveQueueDiagnosticsStore.resetSamplerStatusForTest()
            isolatedPrefs.edit().clear().commit()
            root.deleteRecursively()
        }
    }

    @Test fun serviceDestroyedMarkerStaysUnconfirmedAndLaterFinishOrActiveGenerationWins() {
        prefs.edit().clear().commit()
        try {
            val generation = "raw-generation-destroyed"
            val fp = RecorderLiveQueueDiagnosticsStore.fingerprint(generation)
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, generation, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 2_000L, nowElapsedMs = 2_000L,
            )
            RecorderLiveQueueDiagnosticsStore.markServiceDestroyed(
                prefs, generation, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 3_000L, nowElapsedMs = 3_000L,
            )
            var read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, recorderServiceAlive = false, expectedGenerationFingerprint = fp, nowElapsedMs = 3_100L,
            )
            assertNull("destroyed service must not leave an ACTIVE current snapshot", read.current)
            assertNull(read.staleCurrent)
            assertEquals(fp, read.lastEnded?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, read.lastEnded?.state)
            assertEquals(RecorderTerminalReason.SERVICE_DESTROYED, read.lastEnded?.terminalReason)
            val destroyedReport = RecorderLiveQueueDiagnosticsFormat.report(read)
            assertTrue(destroyedReport.contains("Dienstzusammenbruch"))
            assertTrue(destroyedReport.contains("Terminal nach Drain nicht bestätigt"))

            // A late sampler tick of the destroyed generation cannot resurrect it as current.
            RecorderLiveQueueDiagnosticsStore.publish(
                prefs, generation, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 3_500L, nowElapsedMs = 3_500L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(prefs, true, fp, nowElapsedMs = 3_600L)
            assertNull(read.current)

            // A real drained finish for the same generation remains authoritative after the best-effort marker.
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, generation, snapshot().copy(inFlight = 0), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 4_000L, nowElapsedMs = 4_000L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(prefs, false, fp, nowElapsedMs = 4_100L)
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED, read.lastEnded?.state)
            assertEquals(RecorderTerminalReason.CLEAN_STOP, read.lastEnded?.terminalReason)
            assertEquals(fp, read.lastCompleted?.generationFingerprint)
            RecorderLiveQueueDiagnosticsStore.markServiceDestroyed(
                prefs, generation, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 4_500L, nowElapsedMs = 4_500L,
            )
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED,
                RecorderLiveQueueDiagnosticsStore.read(prefs, false, fp, nowElapsedMs = 4_600L).lastEnded?.state)

            // A marker for another generation cannot overwrite the active generation.
            val active = "raw-generation-active"
            val activeFp = RecorderLiveQueueDiagnosticsStore.fingerprint(active)
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, active, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 5_000L, nowMs = 5_100L, nowElapsedMs = 5_100L,
            )
            RecorderLiveQueueDiagnosticsStore.markServiceDestroyed(
                prefs, "raw-generation-other", snapshot(), storePhases(),
                generationStartedAtElapsedMs = 4_000L, nowMs = 6_100L, nowElapsedMs = 6_100L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(prefs, true, activeFp, nowElapsedMs = 6_200L)
            assertEquals(activeFp, read.current?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.ACTIVE, read.current?.state)
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun samplerStatusIsExposedWithGenerationAndProcessFencingAndLegacyStaysUnknown() {
        RecorderLiveQueueDiagnosticsStore.resetSamplerStatusForTest()
        prefs.edit().clear().commit()
        try {
            val legacy = RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false)
            assertNull(legacy.samplerStatus)
            assertTrue(RecorderLiveQueueDiagnosticsFormat.report(legacy)
                .contains("Sampler-Status: UNBEKANNT"))

            val generation = "raw-sampler-wired-generation"
            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                generation, RecorderSamplerOperation.BEGIN, true, nowMs = 10_000L,
            )
            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                generation, RecorderSamplerOperation.SCHEDULE, true, nowMs = 10_010L,
            )
            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                generation, RecorderSamplerOperation.PUBLISH, true, nowMs = 25_000L,
            )
            val read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, recorderServiceAlive = true,
                expectedGenerationFingerprint = RecorderLiveQueueDiagnosticsStore.fingerprint(generation),
                nowElapsedMs = 1_000L,
            )
            val status = requireNotNull(read.samplerStatus)
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(generation), status.generationFingerprint)
            assertEquals(RecorderSamplerState.RUNNING, status.state)
            assertEquals(3L, status.attempts)
            assertEquals(3L, status.successes)
            assertEquals(0L, status.failures)
            val report = RecorderLiveQueueDiagnosticsFormat.report(read)
            assertTrue(report.contains("Sampler-Status: Zustand=RUNNING"))
            assertTrue(report.contains("Operationen Versuche=3, Erfolge=3, Fehler=0"))
            assertFalse("raw generation string must not be exported", report.contains(generation))

            val otherProcess = RecorderLiveQueueDiagnosticsStore.read(
                prefs, recorderServiceAlive = true,
                expectedGenerationFingerprint = RecorderLiveQueueDiagnosticsStore.fingerprint(generation),
                nowElapsedMs = 1_000L, processInstanceId = "other-process",
            )
            assertNull("status from another process must stay unknown", otherProcess.samplerStatus)
            assertTrue(RecorderLiveQueueDiagnosticsFormat.report(otherProcess)
                .contains("Sampler-Status: UNBEKANNT"))
        } finally {
            RecorderLiveQueueDiagnosticsStore.resetSamplerStatusForTest()
            prefs.edit().clear().commit()
        }
    }

    @Test fun activeAndCompletedGenerationsStaySeparateAndLateSamplesAreIgnored() {
        prefs.edit().clear().commit()
        try {
            val first = "raw-generation-one"
            RecorderLiveQueueDiagnosticsStore.begin(prefs, first, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L)
            RecorderLiveQueueDiagnosticsStore.publish(prefs, first, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L)
            RecorderLiveQueueDiagnosticsStore.publish(prefs, "raw-old-generation", snapshot(),
                generationStartedAtElapsedMs = 500L)

            val active = RecorderLiveQueueDiagnosticsStore.read(
                prefs, recorderServiceAlive = true,
                expectedGenerationFingerprint = RecorderLiveQueueDiagnosticsStore.fingerprint(first),
                nowElapsedMs = 1_100L,
            )
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(first), active.current?.generationFingerprint)
            val activeReport = RecorderLiveQueueDiagnosticsFormat.report(active)
            assertTrue(activeReport.contains("Queue=1, Peak=3"))
            assertTrue(activeReport.contains("angenommen=7"))
            assertTrue(activeReport.contains("persistiert=4"))
            assertTrue(activeReport.contains("Admission-Rejections=2, Executor-Rejections=1"))
            assertTrue(activeReport.contains("Wartezeit max=44 ms"))
            assertTrue(activeReport.contains("Writer max=100 ms"))
            assertTrue(activeReport.contains("Store max=80 ms"))
            assertTrue(activeReport.contains("SQLite BUSY retries=2"))
            assertTrue(activeReport.contains("Snapshot="))
            assertTrue(activeReport.contains("Store-Unterphase=WRITE_GATE_WAIT, Alter=42 ms"))
            assertTrue(activeReport.contains("Gate-Eigentümer=FIT_IMPORT"))
            assertTrue(activeReport.contains("SQLITE_BUSY_BACKOFF n=2 gesamt=500ms max=250ms"))
            assertTrue(activeReport.contains("Gate-Eigentümer-Historie"))
            assertTrue(activeReport.contains("FIT_IMPORT n=2 gesamt=500ms max=300ms"))
            assertTrue(activeReport.contains("UNBEKANNT n=1 gesamt=40ms max=40ms"))
            assertTrue(activeReport.contains("Langsamster Schreibauftrag: Dauer=3100 ms"))
            assertTrue(activeReport.contains("SQLite-Versuche=6"))
            assertTrue(activeReport.contains("EVENT_BUILD=UNBEKANNT"))
            assertTrue(activeReport.contains("SQLITE_AUTOCOMMIT_INSERT=2550ms"))
            assertTrue(activeReport.contains("letzter Fehlercode=sqlite_busy_exhausted"))
            assertTrue(activeReport.contains("Korrelation letzte Gate-Wartezeit: Anfangssample beim Eintritt (keine Eigentümerintervalle; Wechsel/Übergangszeit UNKNOWN): Gate-Eigentümer=BACKUP, Maintenance=FIT_IMPORT, Backup=SNAPSHOT, Import=ja"))
            assertFalse(activeReport.contains(first))

            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, first, snapshot().copy(inFlight = 0), clean = true, storePhases = storePhases(),
            )
            assertNull(RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false).current)
            assertEquals(
                RecorderLiveQueueDiagnosticsStore.fingerprint(first),
                RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false).lastCompleted?.generationFingerprint,
            )

            val second = "raw-generation-two"
            RecorderLiveQueueDiagnosticsStore.begin(prefs, second, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 2_000L)
            RecorderLiveQueueDiagnosticsStore.publish(prefs, first, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L)
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, second, snapshot(), clean = false, storePhases = storePhases(),
                generationStartedAtElapsedMs = 2_000L,
            )
            val ended = RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false)
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(first), ended.lastCompleted?.generationFingerprint)
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(second), ended.lastEnded?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.ENDED_WITH_ERROR, ended.lastEnded?.state)

            // A prior active generation without a terminal snapshot may have died between samples;
            // report its end as unconfirmed, not as a product write error.
            RecorderLiveQueueDiagnosticsStore.begin(prefs, "raw-generation-three", snapshot(), storePhases(),
                generationStartedAtElapsedMs = 3_000L)
            RecorderLiveQueueDiagnosticsStore.begin(prefs, "raw-generation-four", snapshot(), storePhases(),
                generationStartedAtElapsedMs = 4_000L)
            val unconfirmed = RecorderLiveQueueDiagnosticsStore.read(
                prefs, recorderServiceAlive = true,
                expectedGenerationFingerprint = RecorderLiveQueueDiagnosticsStore.fingerprint("raw-generation-four"),
                nowElapsedMs = 4_100L,
            )
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, unconfirmed.lastEnded?.state)
            assertTrue(RecorderLiveQueueDiagnosticsFormat.report(unconfirmed)
                .contains("Abbruchursache UNBEKANNT"))
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun recorderSnapshotStaysReadableWhileWriterTaskIsBlockedOutsideQueueMonitor() {
        prefs.edit().clear().commit()
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val queue = BoundedLiveWriteQueue(capacity = 4)
        try {
            val result = queue.submit {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                LiveWriteOutcome.PERSISTED
            }
            assertTrue(result.accepted)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val started = System.nanoTime()
            val snapshot = queue.snapshot()
            RecorderLiveQueueDiagnosticsStore.begin(prefs, "blocked-writer-generation", snapshot, null)
            val read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, recorderServiceAlive = true,
                expectedGenerationFingerprint = RecorderLiveQueueDiagnosticsStore.fingerprint("blocked-writer-generation"),
            )
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("diagnostic snapshot must not wait for a blocked writer task, took ${elapsedMs}ms", elapsedMs < 500L)
            assertEquals(1, snapshot.inFlight)
            assertEquals(BoundedLiveWriteQueue.ProcessingPhase.WRITER, snapshot.phase)
            assertEquals(RecorderGenerationQueueSample.State.ACTIVE, read.current?.state)
            assertTrue(RecorderLiveQueueDiagnosticsFormat.report(read).contains("Queue=1"))
            assertTrue(RecorderLiveQueueDiagnosticsFormat.report(read).contains("aktive Phase=WRITER"))
        } finally {
            release.countDown()
            queue.shutdown()
            prefs.edit().clear().commit()
        }
    }

    @Test fun missingAndStaleSnapshotsAreExplicitlyUnknown() {
        prefs.edit().clear().commit()
        try {
            val missing = RecorderLiveQueueDiagnosticsFormat.report(
                RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false)
            )
            assertTrue(missing.contains("Aktuelle Generation: UNBEKANNT"))
            assertTrue(missing.contains("Zuletzt sauber abgeschlossene Generation: UNBEKANNT"))

            RecorderLiveQueueDiagnosticsStore.begin(prefs, "stale-generation", snapshot(), storePhases())
            val stale = RecorderLiveQueueDiagnosticsFormat.report(
                RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false)
            )
            assertTrue(stale.contains("Dienst beendet; letzter Snapshot ist veraltet"))
            assertTrue(stale.contains("Zuletzt beobachtete Generation"))
        } finally {
            prefs.edit().clear().commit()
        }
    }


    @Test fun publishRecoversMissingOrFailedBeginAndDelayedSamplesCannotResurrectOldGeneration() {
        prefs.edit().clear().commit()
        try {
            val first = "raw-generation-recovery-a"
            val second = "raw-generation-recovery-b"
            val third = "raw-generation-recovery-c"
            // Simulated failed begin: no current slot exists, first publish must initialize it.
            RecorderLiveQueueDiagnosticsStore.publish(
                prefs, first, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 2_000L, nowElapsedMs = 2_000L,
            )
            var read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, RecorderLiveQueueDiagnosticsStore.fingerprint(first),
                nowElapsedMs = 2_500L,
            )
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(first), read.current?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.ACTIVE, read.current?.state)

            // Corrupt current payload: next successful publish must recover instead of staying silent forever.
            prefs.edit().putString("current", "{broken-json").commit()
            RecorderLiveQueueDiagnosticsStore.publish(
                prefs, first, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 3_000L, nowElapsedMs = 3_000L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, RecorderLiveQueueDiagnosticsStore.fingerprint(first), nowElapsedMs = 3_100L,
            )
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(first), read.current?.generationFingerprint)

            // Newer generation replaces an older ACTIVE slot; the older one stays as UNCONFIRMED history.
            RecorderLiveQueueDiagnosticsStore.publish(
                prefs, second, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 4_000L, nowElapsedMs = 4_000L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, RecorderLiveQueueDiagnosticsStore.fingerprint(second), nowElapsedMs = 4_100L,
            )
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(second), read.current?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, read.lastEnded?.state)
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(first), read.lastEnded?.generationFingerprint)

            // A delayed old sampler cannot overwrite the newer active generation.
            RecorderLiveQueueDiagnosticsStore.publish(
                prefs, first, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 5_000L, nowElapsedMs = 5_000L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, RecorderLiveQueueDiagnosticsStore.fingerprint(second), nowElapsedMs = 5_100L,
            )
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(second), read.current?.generationFingerprint)

            // Finish works even when begin failed / no current matched, and old delayed publish stays ignored.
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, second, snapshot(), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 6_000L, nowElapsedMs = 6_000L,
            )
            RecorderLiveQueueDiagnosticsStore.publish(
                prefs, first, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 7_000L, nowElapsedMs = 7_000L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, RecorderLiveQueueDiagnosticsStore.fingerprint(second), nowElapsedMs = 7_100L,
            )
            assertNull("finished generation must not be resurrected", read.current)
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED, read.lastCompleted?.state)
            assertNull(read.staleCurrent)

            // A genuinely newer generation may recover after a finish.
            RecorderLiveQueueDiagnosticsStore.publish(
                prefs, third, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 3_000L, nowMs = 8_000L, nowElapsedMs = 8_000L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, RecorderLiveQueueDiagnosticsStore.fingerprint(third), nowElapsedMs = 8_100L,
            )
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(third), read.current?.generationFingerprint)
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun freshnessGenerationProcessAndClockContractsKeepStaleDataHistorical() {
        prefs.edit().clear().commit()
        try {
            val generation = "raw-generation-freshness"
            val fp = RecorderLiveQueueDiagnosticsStore.fingerprint(generation)
            val process = "process-a"
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, generation, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 10_000L, nowElapsedMs = 2_000L,
                processInstanceId = process,
            )
            var read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, fp, nowMs = 10_000L, nowElapsedMs = 2_000L, processInstanceId = process,
            )
            assertEquals(fp, read.current?.generationFingerprint)
            assertEquals(0L, read.snapshotAgeMs)
            assertNull(read.currentUnavailableReason)

            val limit = RecorderLiveQueueDiagnosticsStore.FRESHNESS_LIMIT_MS
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, fp, nowElapsedMs = 2_000L + limit, processInstanceId = process,
            )
            assertEquals("age at limit remains current", fp, read.current?.generationFingerprint)

            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, fp, nowElapsedMs = 2_000L + limit + 1L, processInstanceId = process,
            )
            assertNull(read.current)
            assertEquals(fp, read.staleCurrent?.generationFingerprint)
            assertEquals(RecorderCurrentUnavailableReason.SNAPSHOT_STALE, read.currentUnavailableReason)
            val staleReport = RecorderLiveQueueDiagnosticsFormat.report(read)
            assertTrue(staleReport.contains("Snapshot veraltet"))
            assertTrue(staleReport.contains("Alter ${limit + 1L} ms"))
            assertTrue(staleReport.contains("Zuletzt beobachtete Generation"))
            assertFalse("stale snapshot must not be labelled current", staleReport.contains("Aktuelle Generation: id=$fp"))

            assertEquals(
                RecorderCurrentUnavailableReason.GENERATION_MISMATCH,
                RecorderLiveQueueDiagnosticsStore.read(
                    prefs, true, "0000000000000000", nowElapsedMs = 2_000L, processInstanceId = process,
                ).currentUnavailableReason,
            )
            assertEquals(
                RecorderCurrentUnavailableReason.GENERATION_UNKNOWN,
                RecorderLiveQueueDiagnosticsStore.read(
                    prefs, true, null, nowElapsedMs = 2_000L, processInstanceId = process,
                ).currentUnavailableReason,
            )
            assertEquals(
                RecorderCurrentUnavailableReason.PROCESS_CHANGED,
                RecorderLiveQueueDiagnosticsStore.read(
                    prefs, true, fp, nowElapsedMs = 2_000L, processInstanceId = "process-b",
                ).currentUnavailableReason,
            )
            assertEquals(
                RecorderCurrentUnavailableReason.SERVICE_NOT_ALIVE,
                RecorderLiveQueueDiagnosticsStore.read(
                    prefs, false, fp, nowElapsedMs = 2_000L, processInstanceId = process,
                ).currentUnavailableReason,
            )

            // Wall-clock rollback/forward cannot make an old monotonic snapshot fresh.
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, fp, nowMs = 1_000L, nowElapsedMs = 2_000L + limit + 1L, processInstanceId = process,
            )
            assertEquals(RecorderCurrentUnavailableReason.SNAPSHOT_STALE, read.currentUnavailableReason)

            // Legacy Build-6181 payload without process/monotonic metadata can never become current.
            val stored = org.json.JSONObject(requireNotNull(prefs.getString("current", null)))
            stored.remove("process_instance_id")
            stored.remove("sampled_at_elapsed_ms")
            stored.remove("started_at_elapsed_ms")
            prefs.edit().putString("current", stored.toString()).commit()
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, fp, nowElapsedMs = 2_000L, processInstanceId = process,
            )
            assertNull(read.current)
            assertEquals(RecorderCurrentUnavailableReason.PROCESS_UNKNOWN, read.currentUnavailableReason)
            assertEquals(fp, read.staleCurrent?.generationFingerprint)
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun virtualLongRunningSamplerTicksStayCurrentAndExpireWithoutRealSleep() {
        prefs.edit().clear().commit()
        try {
            val generation = "raw-generation-virtual-77m"
            val fp = RecorderLiveQueueDiagnosticsStore.fingerprint(generation)
            val process = "process-virtual"
            val startElapsed = 1_000L
            val startWall = 10_000L
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, generation, snapshot(), storePhases(),
                generationStartedAtElapsedMs = startElapsed, nowMs = startWall, nowElapsedMs = startElapsed,
                processInstanceId = process,
            )
            val interval = RecorderLiveQueueDiagnosticsStore.SAMPLER_INTERVAL_MS
            val ticks = (77L * 60_000L) / interval
            var elapsed = startElapsed
            repeat(ticks.toInt()) {
                elapsed += interval
                RecorderLiveQueueDiagnosticsStore.publish(
                    prefs, generation, snapshot(), storePhases(),
                    generationStartedAtElapsedMs = startElapsed,
                    nowMs = startWall + (elapsed - startElapsed), nowElapsedMs = elapsed,
                    processInstanceId = process,
                )
            }
            var read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, fp, nowMs = startWall + (elapsed - startElapsed),
                nowElapsedMs = elapsed, processInstanceId = process,
            )
            assertEquals("virtual ticks must keep current generation fresh", fp, read.current?.generationFingerprint)
            assertEquals(0L, read.snapshotAgeMs)
            // One missed tick is tolerated, more than the 45 s window becomes explicitly stale.
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, fp, nowElapsedMs = elapsed + interval, processInstanceId = process,
            )
            assertEquals(fp, read.current?.generationFingerprint)
            read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, fp, nowElapsedMs = elapsed + RecorderLiveQueueDiagnosticsStore.FRESHNESS_LIMIT_MS + 1L,
                processInstanceId = process,
            )
            assertNull(read.current)
            assertEquals(RecorderCurrentUnavailableReason.SNAPSHOT_STALE, read.currentUnavailableReason)
        } finally {
            prefs.edit().clear().commit()
        }
    }


    @Test fun legacyEncodedOwnerEvidenceIsMarkedUnverifiedAndNeverPresentedAsIntervalAttribution() {
        prefs.edit().clear().commit()
        try {
            val generation = "raw-generation-legacy-owner"
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, generation, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 2_000L, nowElapsedMs = 2_000L,
            )
            val root = org.json.JSONObject(requireNotNull(prefs.getString("current", null)))
            val phases = root.getJSONObject("store_phases")
            phases.remove("gate_owner_evidence")
            val history = phases.getJSONArray("gate_owner_history")
            for (index in 0 until history.length()) {
                history.getJSONObject(index).remove("sample_point")
            }
            val task = phases.getJSONObject("task_diagnostics")
            task.getJSONObject("last_wait_correlation").remove("sample_point")
            task.getJSONObject("slowest_task_correlation").remove("sample_point")
            prefs.edit().putString("current", root.toString()).commit()

            val read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, RecorderLiveQueueDiagnosticsStore.fingerprint(generation), nowElapsedMs = 2_000L,
            )
            val snapshotRead = requireNotNull(read.current?.storePhases)
            assertEquals(RecorderGateOwnerEvidence.LEGACY_UNVERIFIED_ENTRY_SAMPLE_ONLY, snapshotRead.gateOwnerEvidence)
            assertTrue(snapshotRead.gateOwnerHistory.all { it.samplePoint == RecorderOwnerSamplePoint.LEGACY_UNSPECIFIED })
            assertEquals(RecorderOwnerSamplePoint.LEGACY_UNSPECIFIED,
                snapshotRead.taskDiagnostics?.lastWaitCorrelation?.samplePoint)
            val report = RecorderLiveQueueDiagnosticsFormat.report(read)
            assertTrue(report.contains("Legacy-Anfangssample ohne Kennzeichnung"))
            assertTrue(report.contains("Anfangssample (Legacy ohne Kennzeichnung)"))
            assertTrue(report.contains("KEINE Eigentümerintervalle"))
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun samplerPublishReturnValueAndStoppedStatusNeverPretendSuccess() {
        RecorderLiveQueueDiagnosticsStore.resetSamplerStatusForTest()
        prefs.edit().clear().commit()
        try {
            val first = "raw-publish-result-a"
            val second = "raw-publish-result-b"
            assertTrue(RecorderLiveQueueDiagnosticsStore.publish(
                prefs, first, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 2_000L, nowElapsedMs = 2_000L,
            ))
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, second, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 3_000L, nowElapsedMs = 3_000L,
            )
            assertFalse("delayed old generation publish must report discard",
                RecorderLiveQueueDiagnosticsStore.publish(
                    prefs, first, snapshot(), storePhases(),
                    generationStartedAtElapsedMs = 1_000L, nowMs = 3_100L, nowElapsedMs = 3_100L,
                ))
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, second, snapshot(), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 4_000L, nowElapsedMs = 4_000L,
            )
            assertFalse("finished generation publish must report discard",
                RecorderLiveQueueDiagnosticsStore.publish(
                    prefs, second, snapshot(), storePhases(),
                    generationStartedAtElapsedMs = 2_000L, nowMs = 4_100L, nowElapsedMs = 4_100L,
                ))

            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                second, RecorderSamplerOperation.BEGIN, true, nowMs = 10L,
            )
            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                second, RecorderSamplerOperation.SCHEDULE, true, nowMs = 11L,
            )
            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                second, RecorderSamplerOperation.PUBLISH, true, nowMs = 12L,
            )
            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                second, RecorderSamplerOperation.STOP, true, nowMs = 13L,
            )
            val stopped = requireNotNull(RecorderLiveQueueDiagnosticsStore.currentSamplerStatus())
            assertEquals(RecorderSamplerState.STOPPED, stopped.state)
            val attemptsAtStop = stopped.attempts
            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                second, RecorderSamplerOperation.PUBLISH, true, nowMs = 14L,
            )
            RecorderLiveQueueDiagnosticsStore.recordSamplerOperation(
                second, RecorderSamplerOperation.PUBLISH, false,
                RecorderSamplerErrorCategory.PUBLISH_DISCARDED, nowMs = 15L,
            )
            val afterLateTicks = requireNotNull(RecorderLiveQueueDiagnosticsStore.currentSamplerStatus())
            assertEquals("late tick must not turn stopped sampler into RUNNING/FAILED",
                RecorderSamplerState.STOPPED, afterLateTicks.state)
            assertEquals("late tick after stop must not count as success/failure", attemptsAtStop, afterLateTicks.attempts)
            assertNull(afterLateTicks.lastErrorCategory)
            assertTrue(RecorderLiveQueueDiagnosticsFormat.report(RecorderLiveQueueDiagnostics(
                null, null, null, null,
                currentUnavailableReason = RecorderCurrentUnavailableReason.SERVICE_NOT_ALIVE,
                samplerStatus = afterLateTicks,
            )).contains("Sampler-Status: Zustand=STOPPED"))
        } finally {
            RecorderLiveQueueDiagnosticsStore.resetSamplerStatusForTest()
            prefs.edit().clear().commit()
        }
    }

    @Test fun terminalFallbacksAndLateFinishesAcrossGenerationsRespectOrdering() {
        prefs.edit().clear().commit()
        try {
            val a = "raw-order-a"
            val b = "raw-order-b"
            val c = "raw-order-c"
            val d = "raw-order-d"
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, a, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 2_000L, nowElapsedMs = 2_000L,
            )
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, b, snapshot().copy(peakInFlight = 5), storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 3_000L, nowElapsedMs = 3_000L,
            )
            val aFp = RecorderLiveQueueDiagnosticsStore.fingerprint(a)
            val bFp = RecorderLiveQueueDiagnosticsStore.fingerprint(b)
            val cFp = RecorderLiveQueueDiagnosticsStore.fingerprint(c)
            // Old generation finish/marker/publish cannot touch newer active generation B.
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, a, snapshot(), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 3_100L, nowElapsedMs = 3_100L,
            )
            RecorderLiveQueueDiagnosticsStore.markServiceDestroyed(
                prefs, a, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 3_200L, nowElapsedMs = 3_200L,
            )
            assertFalse(RecorderLiveQueueDiagnosticsStore.publish(
                prefs, a, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 3_300L, nowElapsedMs = 3_300L,
            ))
            var read = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, expectedGenerationFingerprint = bFp, nowElapsedMs = 3_400L,
            )
            assertEquals(bFp, read.current?.generationFingerprint)
            assertEquals(5, read.current?.queue?.peakInFlight)

            // Equal monotonic start time: newer active C wins over old B; late B callbacks are fenced.
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, c, snapshot().copy(peakInFlight = 7), storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 4_000L, nowElapsedMs = 4_000L,
            )
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, b, snapshot(), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 4_100L, nowElapsedMs = 4_100L,
            )
            RecorderLiveQueueDiagnosticsStore.markServiceDestroyed(
                prefs, b, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 4_200L, nowElapsedMs = 4_200L,
            )
            assertFalse(RecorderLiveQueueDiagnosticsStore.publish(
                prefs, b, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 4_300L, nowElapsedMs = 4_300L,
            ))
            read = RecorderLiveQueueDiagnosticsStore.read(prefs, true, expectedGenerationFingerprint = cFp,
                nowElapsedMs = 4_400L)
            assertEquals(cFp, read.current?.generationFingerprint)
            assertEquals(7, read.current?.queue?.peakInFlight)

            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, c, snapshot().copy(peakInFlight = 7), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 5_000L, nowElapsedMs = 5_000L,
            )
            // Newer generation finished without ACTIVE slot; old B callback cannot overwrite C terminal evidence.
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, b, snapshot().copy(peakInFlight = 99), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 5_100L, nowElapsedMs = 5_100L,
            )
            RecorderLiveQueueDiagnosticsStore.markServiceDestroyed(
                prefs, b, snapshot().copy(peakInFlight = 99), storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 5_200L, nowElapsedMs = 5_200L,
            )
            assertFalse(RecorderLiveQueueDiagnosticsStore.publish(
                prefs, b, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 2_000L, nowMs = 5_300L, nowElapsedMs = 5_300L,
            ))
            read = RecorderLiveQueueDiagnosticsStore.read(prefs, false, expectedGenerationFingerprint = cFp)
            assertNull(read.current)
            assertEquals(cFp, read.lastEnded?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED, read.lastEnded?.state)
            assertEquals(cFp, read.lastCompleted?.generationFingerprint)
            assertEquals(7, read.lastEnded?.queue?.peakInFlight)

            // A genuinely newer generation D may finish; failed finish fallback never fakes completion and a real
            // finish for the same generation remains authoritative.
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, d, snapshot().copy(peakInFlight = 8), storePhases(),
                generationStartedAtElapsedMs = 3_000L, nowMs = 6_000L, nowElapsedMs = 6_000L,
            )
            val dFp = RecorderLiveQueueDiagnosticsStore.fingerprint(d)
            RecorderLiveQueueDiagnosticsStore.markTerminalExportFailed(
                prefs, d, snapshot().copy(peakInFlight = 8), storePhases(),
                generationStartedAtElapsedMs = 3_000L, nowMs = 6_100L, nowElapsedMs = 6_100L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(prefs, false, expectedGenerationFingerprint = dFp)
            assertNull(read.current)
            assertEquals(dFp, read.lastEnded?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, read.lastEnded?.state)
            assertEquals(RecorderTerminalReason.TERMINAL_EXPORT_FAILED, read.lastEnded?.terminalReason)
            assertTrue(RecorderLiveQueueDiagnosticsFormat.report(read).contains("Terminalexport fehlgeschlagen"))
            assertFalse("a failed terminal export must not create lastCompleted",
                read.lastCompleted?.generationFingerprint == dFp)
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, d, snapshot(), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 3_000L, nowMs = 6_200L, nowElapsedMs = 6_200L,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(prefs, false, expectedGenerationFingerprint = dFp)
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED, read.lastEnded?.state)
            assertEquals(RecorderTerminalReason.CLEAN_STOP, read.lastEnded?.terminalReason)
            assertEquals(dFp, read.lastCompleted?.generationFingerprint)
            assertTrue("old A evidence still cannot overwrite D after finish",
                !RecorderLiveQueueDiagnosticsStore.publish(prefs, a, snapshot(), storePhases(),
                    generationStartedAtElapsedMs = 1_000L, nowMs = 6_300L, nowElapsedMs = 6_300L))
            assertEquals(aFp, RecorderLiveQueueDiagnosticsStore.fingerprint(a))
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun corruptSnapshotPayloadIsRecoveredWithoutBlockingValidTerminalMarkerAndProcessChangeFencesOld() {
        prefs.edit().clear().commit()
        try {
            val gen = "raw-corrupt-snapshot"
            val fp = RecorderLiveQueueDiagnosticsStore.fingerprint(gen)
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, gen, snapshot(), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 2_000L, nowElapsedMs = 2_000L,
            )
            prefs.edit().putString("current", "{broken").commit()
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, gen, snapshot().copy(inFlight = 0), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 3_000L, nowElapsedMs = 3_000L,
            )
            var read = RecorderLiveQueueDiagnosticsStore.read(prefs, false, expectedGenerationFingerprint = fp)
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED, read.lastEnded?.state)
            assertEquals(fp, read.lastCompleted?.generationFingerprint)

            // Process change: stale current from another process is never exposed as current; new process takes over.
            val oldProcessGen = "raw-process-old"
            val newProcessGen = "raw-process-new"
            RecorderLiveQueueDiagnosticsStore.begin(
                prefs, oldProcessGen, snapshot().copy(peakInFlight = 3), storePhases(),
                generationStartedAtElapsedMs = 1_000L, nowMs = 4_000L, nowElapsedMs = 1_000L,
                processInstanceId = "process-old",
            )
            val newProcessFp = RecorderLiveQueueDiagnosticsStore.fingerprint(newProcessGen)
            assertTrue(RecorderLiveQueueDiagnosticsStore.publish(
                prefs, newProcessGen, snapshot().copy(peakInFlight = 6), storePhases(),
                generationStartedAtElapsedMs = 500L, nowMs = 4_500L, nowElapsedMs = 500L,
                processInstanceId = "process-new",
            ))
            val oldRead = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, expectedGenerationFingerprint = RecorderLiveQueueDiagnosticsStore.fingerprint(oldProcessGen),
                nowElapsedMs = 600L, processInstanceId = "process-old",
            )
            assertNull("old process snapshot is not current for new process", oldRead.current)
            assertEquals(RecorderCurrentUnavailableReason.PROCESS_CHANGED, oldRead.currentUnavailableReason)
            val newRead = RecorderLiveQueueDiagnosticsStore.read(
                prefs, true, expectedGenerationFingerprint = newProcessFp,
                nowElapsedMs = 600L, processInstanceId = "process-new",
            )
            assertEquals(newProcessFp, newRead.current?.generationFingerprint)
            assertEquals(6, newRead.current?.queue?.peakInFlight)
            RecorderLiveQueueDiagnosticsStore.finish(
                prefs, newProcessGen, snapshot().copy(peakInFlight = 6), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = 500L, nowMs = 4_700L, nowElapsedMs = 700L,
                processInstanceId = "process-new",
            )
            val newTerminal = RecorderLiveQueueDiagnosticsStore.read(
                prefs, false, expectedGenerationFingerprint = newProcessFp,
                nowElapsedMs = 800L, processInstanceId = "process-new",
            )
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED, newTerminal.lastEnded?.state)
            assertEquals(newProcessFp, newTerminal.lastCompleted?.generationFingerprint)
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun publicServiceWrappersSampleWithCurrentMonotonicTimeNotGenerationStart() {
        prefs.edit().clear().commit()
        try {
            val generation = "raw-long-lived-public-wrapper"
            val fp = RecorderLiveQueueDiagnosticsStore.fingerprint(generation)
            val oldStart = android.os.SystemClock.elapsedRealtime() - 120_000L
            RecorderLiveQueueDiagnosticsStore.begin(
                context, generation, snapshot(), storePhases(), generationStartedAtElapsedMs = oldStart,
            )
            var read = RecorderLiveQueueDiagnosticsStore.read(context, true, fp)
            assertEquals(fp, read.current?.generationFingerprint)
            assertTrue("begin timestamp is now, not 120s old generation start: age=${read.snapshotAgeMs}",
                (read.snapshotAgeMs ?: Long.MAX_VALUE) < 10_000L)
            assertTrue("public publish on long-lived generation must be fresh",
                RecorderLiveQueueDiagnosticsStore.publish(
                    context, generation, snapshot(), storePhases(), generationStartedAtElapsedMs = oldStart,
                ))
            read = RecorderLiveQueueDiagnosticsStore.read(context, true, fp)
            assertEquals(fp, read.current?.generationFingerprint)
            assertTrue("publish timestamp is current monotonic time: age=${read.snapshotAgeMs}",
                (read.snapshotAgeMs ?: Long.MAX_VALUE) < 10_000L)
            RecorderLiveQueueDiagnosticsStore.finish(
                context, generation, snapshot().copy(inFlight = 0), clean = true, storePhases = storePhases(),
                generationStartedAtElapsedMs = oldStart,
            )
            read = RecorderLiveQueueDiagnosticsStore.read(context, false, fp)
            assertEquals(RecorderGenerationQueueSample.State.COMPLETED, read.lastCompleted?.state)
            val terminalAge = android.os.SystemClock.elapsedRealtime() -
                (read.lastCompleted?.sampledAtElapsedMs ?: 0L)
            assertTrue("finish timestamp is current monotonic time, not generation start: $terminalAge",
                terminalAge < 10_000L)
        } finally {
            prefs.edit().clear().commit()
        }
    }
}

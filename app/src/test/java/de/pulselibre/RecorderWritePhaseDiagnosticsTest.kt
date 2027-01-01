package de.pulselibre

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderWritePhaseDiagnosticsTest {
    @Test fun activePhaseAndCompletedWaitDurationsAreBoundedAndSeparate() {
        var nowNs = 0L
        var owner: CoordinatedWriteKind? = null
        val tracker = RecorderWritePhaseTracker(nanoTime = { nowNs }, gateOwner = { owner })

        tracker.enter(RecorderWritePhase.APPEND_MONITOR_WAIT)
        nowNs = 2_500_000L
        tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
        owner = CoordinatedWriteKind.FIT_IMPORT
        nowNs = 27_500_000L
        val active = tracker.snapshot()
        assertEquals(RecorderWritePhase.WRITE_GATE_WAIT, active.current)
        assertEquals(25L, active.activeMs)
        assertEquals(CoordinatedWriteKind.FIT_IMPORT, active.gateOwner)
        assertEquals(2L, active.durations[RecorderWritePhase.APPEND_MONITOR_WAIT]?.maxMs)

        owner = null
        nowNs = 42_500_000L
        tracker.finishPhase()
        val finished = tracker.snapshot()
        assertEquals(RecorderWritePhase.IDLE, finished.current)
        assertNull(finished.activeMs)
        assertNull(finished.gateOwner)
        assertEquals(40L, finished.durations[RecorderWritePhase.WRITE_GATE_WAIT]?.maxMs)
        assertEquals(1L, finished.durations[RecorderWritePhase.WRITE_GATE_WAIT]?.count)
        assertTrue("only fixed enum phases are tracked", finished.durations.size <= RecorderWritePhase.entries.size - 1)
    }

    @Test fun stopDrainWaitDoesNotOverwriteActiveWriterPhaseAndDrainedHasNoRunningTime() {
        var nowNs = 0L
        val tracker = RecorderWritePhaseTracker(nanoTime = { nowNs }, gateOwner = { null })
        tracker.enter(RecorderWritePhase.APPEND_MONITOR_WAIT)
        nowNs = 2_000_000L
        tracker.enterDrainWait()
        nowNs = 5_000_000L
        val stopDuringAppend = tracker.snapshot()
        assertEquals("stop must not overwrite the writer phase", RecorderWritePhase.APPEND_MONITOR_WAIT, stopDuringAppend.current)
        assertEquals(5L, stopDuringAppend.activeMs)
        assertTrue("drain wait is not finalized or overwritten into a writer phase",
            stopDuringAppend.durations[RecorderWritePhase.DRAIN_WAIT] == null)

        tracker.enter(RecorderWritePhase.EVENT_BUILD)
        nowNs = 7_000_000L
        tracker.finishPhase()
        val drainedWait = tracker.snapshot()
        assertEquals(RecorderWritePhase.DRAIN_WAIT, drainedWait.current)
        assertEquals("drain wait runs from stop request to writer drain", 5L, drainedWait.activeMs)
        assertEquals(5L, drainedWait.durations.getValue(RecorderWritePhase.APPEND_MONITOR_WAIT).totalMs)
        assertEquals(2L, drainedWait.durations.getValue(RecorderWritePhase.EVENT_BUILD).totalMs)

        nowNs = 9_000_000L
        tracker.enterDrained()
        val drained = tracker.snapshot()
        assertEquals(RecorderWritePhase.DRAINED, drained.current)
        assertNull("DRAINED is terminal and must not accumulate active time", drained.activeMs)
        val wait = drained.durations.getValue(RecorderWritePhase.DRAIN_WAIT)
        assertEquals(1L, wait.count)
        assertEquals(7L, wait.totalMs)
        assertEquals(7L, wait.maxMs)
        nowNs = 500_000_000L
        val later = tracker.snapshot()
        assertEquals(RecorderWritePhase.DRAINED, later.current)
        assertNull("terminal state must not grow a running duration", later.activeMs)
        assertEquals(7L, later.durations.getValue(RecorderWritePhase.DRAIN_WAIT).maxMs)
    }

    @Test fun concurrentStopDrainWaitDoesNotOverwriteActiveWriterTransition() {
        val tracker = RecorderWritePhaseTracker(nanoTime = { System.nanoTime() }, gateOwner = { null })
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val writerFailure = AtomicReference<Throwable?>(null)
        val stopFailure = AtomicReference<Throwable?>(null)
        val writer = Thread({
            try {
                tracker.enter(RecorderWritePhase.APPEND_MONITOR_WAIT)
                writerEntered.countDown()
                releaseWriter.await(5, TimeUnit.SECONDS)
                tracker.enter(RecorderWritePhase.EVENT_BUILD)
                tracker.finishPhase()
            } catch (t: Throwable) {
                writerFailure.set(t)
            }
        }, "phase-writer-concurrent-stop")
        val stopper = Thread({
            try {
                tracker.enterDrainWait()
                stopEntered.countDown()
            } catch (t: Throwable) {
                stopFailure.set(t)
            }
        }, "phase-main-concurrent-stop")
        writer.start()
        try {
            assertTrue(writerEntered.await(5, TimeUnit.SECONDS))
            stopper.start()
            assertTrue(stopEntered.await(5, TimeUnit.SECONDS))
            val duringWriter = tracker.snapshot()
            assertEquals("main-thread DRAIN_WAIT must not overwrite the active writer phase",
                RecorderWritePhase.APPEND_MONITOR_WAIT, duringWriter.current)
            assertTrue("drain wait must not be finalized before the writer drains",
                duringWriter.durations[RecorderWritePhase.DRAIN_WAIT] == null)
            releaseWriter.countDown()
            writer.join(5_000)
            stopper.join(5_000)
            assertTrue("writer failed/alive: ${writerFailure.get()}", !writer.isAlive && writerFailure.get() == null)
            assertTrue("stopper failed: ${stopFailure.get()}", stopFailure.get() == null)
            val afterWriter = tracker.snapshot()
            assertEquals("writer finished, now drain wait is the reported stop state",
                RecorderWritePhase.DRAIN_WAIT, afterWriter.current)
            assertTrue("active writer durations must stay attributed to writer phases",
                afterWriter.durations.getValue(RecorderWritePhase.APPEND_MONITOR_WAIT).count >= 1L &&
                    afterWriter.durations.getValue(RecorderWritePhase.EVENT_BUILD).count >= 1L)
            tracker.enterDrained()
            val drained = tracker.snapshot()
            assertEquals(RecorderWritePhase.DRAINED, drained.current)
            assertNull("DRAINED is terminal and must not accumulate active time", drained.activeMs)
            assertTrue("DRAIN_WAIT must be finalized exactly once on entering DRAINED",
                drained.durations.getValue(RecorderWritePhase.DRAIN_WAIT).count == 1L)
        } finally {
            releaseWriter.countDown()
            writer.join(5_000)
            stopper.join(5_000)
        }
    }

    @Test fun taskDiagnosticsTrackSlowestPhasesAttemptsBackoffsAndHistoricalGateOwner() {
        var nowNs = 0L
        var owner: CoordinatedWriteKind? = null
        var maintenance = false
        var stage = ""
        var backup: BackupProgress.Phase? = null
        val tracker = RecorderWritePhaseTracker(
            nanoTime = { nowNs },
            gateOwner = { owner },
            maintenanceActive = { maintenance },
            maintenanceStage = { stage },
            backupPhase = { backup },
        )
        // Task 1: slow successful task with one BUSY retry and a classified gate wait.
        tracker.beginTask()
        tracker.enter(RecorderWritePhase.APPEND_MONITOR_WAIT)
        nowNs += 5_000_000L
        owner = CoordinatedWriteKind.BACKUP
        maintenance = true
        stage = "FIT-import/backfill"
        backup = BackupProgress.Phase.SNAPSHOT
        tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
        nowNs += 100_000_000L
        backup = BackupProgress.Phase.WRITE
        tracker.enter(RecorderWritePhase.SQLITE_AUTOCOMMIT_INSERT)
        nowNs += 1_000_000_000L
        tracker.enter(RecorderWritePhase.SQLITE_BUSY_BACKOFF)
        nowNs += 250_000_000L
        tracker.enter(RecorderWritePhase.SQLITE_BUSY_RETRY)
        nowNs += 5_000_000L
        tracker.enter(RecorderWritePhase.SQLITE_AUTOCOMMIT_INSERT)
        nowNs += 1_000_000_000L
        tracker.finishPhase()
        tracker.finishTask(CirqaAppendMetrics(
            type = "reading", elapsedNs = 2_360_000_000L, sqliteCallNs = 2_005_000_000L,
            busyRetryWaitNs = 250_000_000L, busyRetries = 1,
            sqliteAttempts = 2, busyBackoffs = 1, errorCode = null, exhausted = false,
        ))
        // Task 2: faster exhausted BUSY task; the historical slowest task/gate owner must persist after reset.
        owner = null
        maintenance = false
        stage = ""
        backup = null
        tracker.beginTask()
        tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
        nowNs += 1_000_000L
        tracker.enter(RecorderWritePhase.EVENT_BUILD)
        nowNs += 20_000_000L
        tracker.finishPhase()
        tracker.finishTask(CirqaAppendMetrics(
            type = "reading", elapsedNs = 20_000_000L, sqliteCallNs = 20_000_000L,
            busyRetryWaitNs = 1_250_000_000L, busyRetries = 6,
            sqliteAttempts = 6, busyBackoffs = 5, errorCode = "sqlite_busy_exhausted", exhausted = true,
        ))

        val snapshot = tracker.snapshot()
        assertNull("current live gate owner is gone after task finish", snapshot.gateOwner)
        assertEquals(RecorderGateOwnerEvidence.ENTRY_SAMPLE_ONLY_NO_INTERVALS, snapshot.gateOwnerEvidence)
        val history = snapshot.gateOwnerHistory
        val backupHistory = history.single { it.kind == CoordinatedWriteKind.BACKUP }
        assertEquals(1L, backupHistory.waitCount)
        assertEquals(100L, backupHistory.totalWaitMs)
        assertEquals(100L, backupHistory.maxWaitMs)
        assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, backupHistory.samplePoint)
        val unknownHistory = history.single { it.kind == null }
        assertEquals(1L, unknownHistory.waitCount)
        assertEquals(1L, unknownHistory.totalWaitMs)
        assertEquals(1L, unknownHistory.maxWaitMs)
        assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, unknownHistory.samplePoint)
        val tasks = requireNotNull(snapshot.taskDiagnostics)
        assertEquals(2L, tasks.completedTasks)
        assertEquals(2_360L, tasks.slowestTaskTotalMs)
        assertEquals(5L, tasks.slowestTaskPhasesMs[RecorderWritePhase.APPEND_MONITOR_WAIT])
        assertEquals(100L, tasks.slowestTaskPhasesMs[RecorderWritePhase.WRITE_GATE_WAIT])
        assertEquals(2_000L, tasks.slowestTaskPhasesMs[RecorderWritePhase.SQLITE_AUTOCOMMIT_INSERT])
        assertEquals(250L, tasks.slowestTaskPhasesMs[RecorderWritePhase.SQLITE_BUSY_BACKOFF])
        assertNull("unobserved EVENT_BUILD phase stays absent/unknown for slowest task",
            tasks.slowestTaskPhasesMs[RecorderWritePhase.EVENT_BUILD])
        assertEquals(2, tasks.slowestTaskSqliteAttempts)
        assertEquals(1, tasks.slowestTaskBusyBackoffs)
        assertEquals(250L, tasks.slowestTaskBusyBackoffMs)
        assertEquals(100L, tasks.slowestTaskGateWaitMs)
        assertNull(tasks.slowestTaskErrorCode)
        assertEquals(false, tasks.slowestTaskExhausted)
        assertEquals(6, tasks.maxSqliteAttemptsPerTask)
        assertEquals(5, tasks.maxBusyBackoffsPerTask)
        assertEquals(1_250L, tasks.maxBusyBackoffWaitMs)
        assertEquals("sqlite_busy_exhausted", tasks.lastErrorCode)
        assertEquals(true, tasks.lastErrorExhausted)
        assertEquals(1L, tasks.exhaustedTaskCount)
        val lastWait = requireNotNull(tasks.lastWaitCorrelation)
        assertEquals(CoordinatedWriteKind.BACKUP, lastWait.gateOwner)
        assertEquals(RecorderMaintenanceCorrelation.FIT_IMPORT, lastWait.maintenance)
        assertEquals(BackupProgress.Phase.SNAPSHOT, lastWait.backupPhase)
        assertEquals(true, lastWait.fitImportActive)
        assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, lastWait.samplePoint)
        val slowestCorrelation = requireNotNull(tasks.slowestTaskCorrelation)
        assertEquals(CoordinatedWriteKind.BACKUP, slowestCorrelation.gateOwner)
        assertEquals(RecorderMaintenanceCorrelation.FIT_IMPORT, slowestCorrelation.maintenance)
        assertEquals(BackupProgress.Phase.SNAPSHOT, slowestCorrelation.backupPhase)
        assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, slowestCorrelation.samplePoint)

        val report = RecorderLiveQueueDiagnosticsFormat.report(RecorderLiveQueueDiagnostics(
            current = RecorderGenerationQueueSample(
                generationFingerprint = "0123456789abcdef", sampledAtMs = 1_800_000_000_000L,
                queue = RecorderQueueDiagnostics.from(BoundedLiveWriteQueue(capacity = 4).snapshot()),
                storePhases = snapshot, state = RecorderGenerationQueueSample.State.ACTIVE,
            ),
            staleCurrent = null, lastCompleted = null, lastEnded = null,
        ))
        assertTrue(report.contains("Langsamster Schreibauftrag: Dauer=2360 ms"))
        assertTrue(report.contains("SQLite-Versuche=2"))
        assertTrue(report.contains("EVENT_BUILD=UNBEKANNT"))
        assertTrue(report.contains("SQLITE_AUTOCOMMIT_INSERT=2000ms"))
        assertTrue(report.contains("Gate-Eigentümer-Historie"))
        assertTrue(report.contains("Anfangssample beim Eintritt in WRITE_GATE_WAIT"))
        assertTrue(report.contains("KEINE Eigentümerintervalle oder kausale Dauerzuordnung"))
        assertTrue(report.contains("BACKUP n=1 gesamt=100ms max=100ms"))
        assertTrue("an unobserved entry sample stays visible as UNKNOWN instead of disappearing",
            report.contains("UNBEKANNT n=1 gesamt=1ms max=1ms"))
        assertTrue(report.contains("KEIN Nachweis des tatsächlichen nativen SQLite-Lock-Halters"))
        assertTrue(report.contains("Korrelation letzte Gate-Wartezeit: Anfangssample beim Eintritt (keine Eigentümerintervalle; Wechsel/Übergangszeit UNKNOWN): Gate-Eigentümer=BACKUP, Maintenance=FIT_IMPORT, Backup=SNAPSHOT, Import=ja"))
        assertTrue(report.contains("sqlite_busy_exhausted"))
        assertTrue(report.contains("ausgeschöpfte Tasks=1"))
    }

    @Suppress("DEPRECATION")
    @Test fun taskDiagnosticsOverheadStaysBoundedInCpuAndAllocation() {
        val tracker = RecorderWritePhaseTracker(
            nanoTime = { System.nanoTime() },
            gateOwner = { null },
            maintenanceActive = { false },
            maintenanceStage = { "" },
            backupPhase = { null },
        )
        val metrics = CirqaAppendMetrics(
            type = "reading", elapsedNs = 1000L, sqliteCallNs = 500L, busyRetryWaitNs = 0L,
            busyRetries = 0, sqliteAttempts = 1, busyBackoffs = 0,
        )
        fun cycle() {
            tracker.beginTask()
            tracker.enter(RecorderWritePhase.APPEND_MONITOR_WAIT)
            tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
            tracker.enter(RecorderWritePhase.SQLITE_AUTOCOMMIT_INSERT)
            tracker.finishPhase()
            tracker.finishTask(metrics)
        }
        repeat(2_000) { cycle() }
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val threadId = Thread.currentThread().id
        val beforeBytes = bean.getThreadAllocatedBytes(threadId)
        val startedNs = System.nanoTime()
        repeat(50_000) { cycle() }
        val elapsedNs = System.nanoTime() - startedNs
        val allocatedBytes = bean.getThreadAllocatedBytes(threadId) - beforeBytes
        println("RECORDER_TASK_DIAGNOSTICS_OVERHEAD per_50k_cycles_alloc=${allocatedBytes}B elapsedMs=${elapsedNs / 1_000_000}")
        assertTrue("task diagnostics must keep CPU/allocation bounded (allocated=$allocatedBytes B, elapsed=${elapsedNs / 1_000_000} ms)",
            allocatedBytes < 5_000_000L && elapsedNs < 5_000_000_000L)
    }

    @Test fun repeatedPhasesAccumulateTotalAndMaximumWithoutUnboundedEntries() {
        var nowNs = 0L
        val tracker = RecorderWritePhaseTracker(nanoTime = { nowNs }, gateOwner = { null })
        tracker.enter(RecorderWritePhase.DATABASE_CONNECTION)
        nowNs += 4_000_000L
        tracker.enter(RecorderWritePhase.SQLITE_AUTOCOMMIT_INSERT)
        nowNs += 8_000_000L
        tracker.enter(RecorderWritePhase.DATABASE_CONNECTION)
        nowNs += 2_000_000L
        tracker.finishPhase()

        val metric = tracker.snapshot().durations.getValue(RecorderWritePhase.DATABASE_CONNECTION)
        assertEquals(2L, metric.count)
        assertEquals(6L, metric.totalMs)
        assertEquals(4L, metric.maxMs)
    }

    @Test fun samplerDoesNotAttachAChangedGateOwnerToAnOlderWaitSnapshot() {
        var nowNs = 0L
        lateinit var tracker: RecorderWritePhaseTracker
        tracker = RecorderWritePhaseTracker(nanoTime = { nowNs }, gateOwner = {
            tracker.enter(RecorderWritePhase.DATABASE_CONNECTION)
            CoordinatedWriteKind.FIT_IMPORT
        })
        tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
        nowNs = 1_000_000L

        val sampled = tracker.snapshot()
        assertEquals(RecorderWritePhase.WRITE_GATE_WAIT, sampled.current)
        assertNull("phase advanced during sampling, so owner is unknown rather than stale", sampled.gateOwner)
        assertEquals(RecorderWritePhase.DATABASE_CONNECTION, tracker.snapshot().current)
    }

    @Test fun concurrentTransitionsAndSnapshotsRemainConsistentWithoutNegativeDurations() {
        val tracker = RecorderWritePhaseTracker()
        val started = CountDownLatch(1)
        val stop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val reader = Thread({
            try {
                started.await(5, TimeUnit.SECONDS)
                while (!stop.get()) {
                    val snapshot = tracker.snapshot()
                    snapshot.activeMs?.let { require(it >= 0L) { "negative active time" } }
                    snapshot.durations.values.forEach { duration ->
                        require(duration.count >= 0L && duration.totalMs >= 0L && duration.maxMs >= 0L)
                    }
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }, "phase-snapshot-reader")
        reader.start()
        started.countDown()
        try {
            repeat(20_000) {
                tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
                tracker.finishPhase()
            }
        } finally {
            stop.set(true)
            reader.join(5_000)
        }
        assertNull("reader failed: ${failure.get()}", failure.get())
        val snapshot = tracker.snapshot()
        assertEquals(RecorderWritePhase.IDLE, snapshot.current)
        assertEquals(20_000L, snapshot.durations.getValue(RecorderWritePhase.WRITE_GATE_WAIT).count)
        assertTrue(snapshot.durations.values.all { it.totalMs >= it.maxMs })
    }

    @Suppress("DEPRECATION")
    @Test fun phaseTransitionsDoNotAllocateUnboundedArraysPerTransition() {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val tracker = RecorderWritePhaseTracker()
        repeat(4_000) {
            tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
            tracker.finishPhase()
        }
        tracker.reset()
        val threadId = Thread.currentThread().id
        // Two short rounds, judged by the minimum: the first round after warm-up may still include JIT/tiering
        // noise on a busy CI worker; per-transition array allocation (formerly ~90 MB / 100k pairs) is still
        // two orders of magnitude above this bound in both rounds.
        val allocations = LongArray(2)
        repeat(2) { round ->
            val before = bean.getThreadAllocatedBytes(threadId)
            repeat(50_000) {
                tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
                tracker.finishPhase()
            }
            allocations[round] = bean.getThreadAllocatedBytes(threadId) - before
        }
        val best = allocations.min()
        println("RECORDER_PHASE_TRACKER_ALLOC per_50k_transition_pairs=${allocations.toList()}B best=${best}B")
        assertTrue("phase transitions must stay allocation-bounded (was ~90 MB per 100k pairs), got ${allocations.toList()} B",
            best < 5_000_000L)
        assertEquals(100_000L, tracker.snapshot().durations.getValue(RecorderWritePhase.WRITE_GATE_WAIT).count)
    }

    @Test fun snapshotDoesNotWaitForStoreOrGateWorkOutsideTracker() {
        val tracker = RecorderWritePhaseTracker()
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = Thread({
            tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
            holding.countDown()
            release.await(5, TimeUnit.SECONDS)
            tracker.finishPhase()
        }, "phase-writer-blocked-outside-tracker")
        writer.start()
        try {
            assertTrue(holding.await(5, TimeUnit.SECONDS))
            val started = System.nanoTime()
            val snapshot = tracker.snapshot()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertEquals(RecorderWritePhase.WRITE_GATE_WAIT, snapshot.current)
            assertTrue("snapshot must not wait for store/gate work, took ${elapsedMs}ms", elapsedMs < 500L)
        } finally {
            release.countDown()
            writer.join(5_000)
        }
        assertEquals(RecorderWritePhase.IDLE, tracker.snapshot().current)
    }
}

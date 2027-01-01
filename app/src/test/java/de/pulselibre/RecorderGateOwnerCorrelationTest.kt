package de.pulselibre

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * AP3/A: dynamically reproduces the known limitation of #1451/#1472 gate-owner evidence using the real fair
 * CirqaSqliteWriteGate. The correction intentionally does not claim interval attribution: entry samples are marked as
 * such, unknown entry samples are kept visible, and actual owner changes during a wait remain UNKNOWN/not attributable.
 */
class RecorderGateOwnerCorrelationTest {
    private fun metrics() = CirqaAppendMetrics(
        type = "reading", elapsedNs = 1_000_000L, sqliteCallNs = 1_000_000L,
        busyRetryWaitNs = 0L, busyRetries = 0, sqliteAttempts = 1, busyBackoffs = 0,
    )

    private fun tracker() = RecorderWritePhaseTracker(
        nanoTime = { System.nanoTime() },
        gateOwner = { CirqaSqliteWriteGate.activeOwner() },
        maintenanceActive = { false },
        maintenanceStage = { "" },
        backupPhase = { null },
    )

    private fun awaitQueued(thread: Thread, timeoutMs: Long = 3_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (CirqaSqliteWriteGate.lock.hasQueuedThread(thread)) return
            Thread.sleep(1)
        }
        fail("thread did not enter the fair gate queue in ${timeoutMs}ms")
    }

    private fun runTrackedGateWrite(
        tracker: RecorderWritePhaseTracker,
        operation: CoordinatedWriteKind,
        entered: CountDownLatch? = null,
        beforeGate: (() -> Unit)? = null,
        afterGate: (() -> Unit)? = null,
    ): Thread = Thread({
        tracker.beginTask()
        tracker.enter(RecorderWritePhase.APPEND_MONITOR_WAIT)
        tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
        beforeGate?.invoke()
        try {
            CirqaSqliteWriteGate.withWrite(operation) {
                entered?.countDown()
                Thread.sleep(1)
            }
        } finally {
            afterGate?.invoke()
            tracker.enter(RecorderWritePhase.SQLITE_AUTOCOMMIT_INSERT)
            tracker.finishPhase()
            tracker.finishTask(metrics())
        }
    }, "tracked-writer-${operation.name}")

    @Test fun scenarioAInitialOwnerIsExplicitlyOnlyAnEntrySample() {
        val tracker = tracker()
        val holderEntered = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val holderFailure = AtomicReference<Throwable?>(null)
        val holder = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
                    holderEntered.countDown()
                    releaseHolder.await(5, TimeUnit.SECONDS)
                }
            } catch (t: Throwable) {
                holderFailure.set(t)
            }
        }, "scenario-a-holder")
        holder.start()
        assertTrue(holderEntered.await(2, TimeUnit.SECONDS))
        val writerFailure = AtomicReference<Throwable?>(null)
        val writer = runTrackedGateWrite(tracker, CoordinatedWriteKind.RECORDER_EVENT)
        writer.setUncaughtExceptionHandler { _, t -> writerFailure.set(t) }
        writer.start()
        try {
            awaitQueued(writer)
            Thread.sleep(25)
            releaseHolder.countDown()
            writer.join(5_000)
            holder.join(5_000)
            assertNull("holder failed: ${holderFailure.get()}", holderFailure.get())
            assertNull("writer failed: ${writerFailure.get()}", writerFailure.get())
            assertFalse(writer.isAlive || holder.isAlive)
            val snapshot = tracker.snapshot()
            assertEquals(RecorderGateOwnerEvidence.ENTRY_SAMPLE_ONLY_NO_INTERVALS, snapshot.gateOwnerEvidence)
            val row = snapshot.gateOwnerHistory.single()
            assertEquals(CoordinatedWriteKind.UNIFIED_REFRESH, row.kind)
            assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, row.samplePoint)
            assertEquals(1L, row.waitCount)
            assertTrue("wait duration is recorded", row.totalWaitMs >= 15L)
            val report = RecorderLiveQueueDiagnosticsFormat.report(RecorderLiveQueueDiagnostics(
                current = RecorderGenerationQueueSample(
                    generationFingerprint = "0123456789abcdef", sampledAtMs = 1_800_000_000_000L,
                    queue = RecorderQueueDiagnostics.from(BoundedLiveWriteQueue(capacity = 4).snapshot()),
                    storePhases = snapshot, state = RecorderGenerationQueueSample.State.ACTIVE,
                ),
                staleCurrent = null, lastCompleted = null, lastEnded = null,
            ))
            assertTrue(report.contains("Anfangssample beim Eintritt in WRITE_GATE_WAIT"))
            assertTrue(report.contains("KEINE Eigentümerintervalle oder kausale Dauerzuordnung"))
            assertTrue(report.contains("Wechsel/Übergangszeit UNKNOWN"))
        } finally {
            releaseHolder.countDown()
            writer.join(5_000)
            holder.join(5_000)
        }
    }

    @Test fun scenarioBOwnerChangesDuringWaitAreNotAttributedToLaterOwners() {
        val tracker = tracker()
        val holderEntered = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val fitEntered = CountDownLatch(1)
        val releaseFit = CountDownLatch(1)
        val rollupEntered = CountDownLatch(1)
        val releaseRollup = CountDownLatch(1)
        val recorderAcquired = CountDownLatch(1)
        val order = Collections.synchronizedList(mutableListOf<CoordinatedWriteKind>())
        val failures = AtomicReference<Throwable?>(null)
        val holder = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
                    holderEntered.countDown()
                    releaseHolder.await(5, TimeUnit.SECONDS)
                }
            } catch (t: Throwable) {
                failures.compareAndSet(null, t)
            }
        }, "scenario-b-holder")
        holder.start()
        assertTrue(holderEntered.await(2, TimeUnit.SECONDS))
        val fit = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.FIT_IMPORT) {
                    order.add(CoordinatedWriteKind.FIT_IMPORT)
                    fitEntered.countDown()
                    releaseFit.await(5, TimeUnit.SECONDS)
                }
            } catch (t: Throwable) {
                failures.compareAndSet(null, t)
            }
        }, "scenario-b-fit")
        fit.start()
        awaitQueued(fit)
        val rollup = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.ROLLUP) {
                    order.add(CoordinatedWriteKind.ROLLUP)
                    rollupEntered.countDown()
                    releaseRollup.await(5, TimeUnit.SECONDS)
                }
            } catch (t: Throwable) {
                failures.compareAndSet(null, t)
            }
        }, "scenario-b-rollup")
        rollup.start()
        awaitQueued(rollup)
        val writer = runTrackedGateWrite(
            tracker, CoordinatedWriteKind.RECORDER_EVENT,
            entered = recorderAcquired,
            afterGate = { order.add(CoordinatedWriteKind.RECORDER_EVENT) },
        )
        writer.start()
        try {
            awaitQueued(writer)
            releaseHolder.countDown()
            assertTrue("FIT_IMPORT gets gate after UNIFIED_REFRESH", fitEntered.await(2, TimeUnit.SECONDS))
            Thread.sleep(35)
            assertFalse("recorder must wait behind already queued FIT/ROLLUP",
                recorderAcquired.await(0, TimeUnit.MILLISECONDS))
            releaseFit.countDown()
            assertTrue("ROLLUP gets gate before recorder", rollupEntered.await(2, TimeUnit.SECONDS))
            Thread.sleep(35)
            assertFalse("recorder must still wait behind ROLLUP",
                recorderAcquired.await(0, TimeUnit.MILLISECONDS))
            releaseRollup.countDown()
            assertTrue("recorder finally acquires gate", recorderAcquired.await(2, TimeUnit.SECONDS))
            writer.join(5_000)
            fit.join(5_000)
            rollup.join(5_000)
            holder.join(5_000)
            assertNull("worker failed: ${failures.get()}", failures.get())
            assertEquals(listOf(
                CoordinatedWriteKind.FIT_IMPORT,
                CoordinatedWriteKind.ROLLUP,
                CoordinatedWriteKind.RECORDER_EVENT,
            ), order)
            val snapshot = tracker.snapshot()
            val history = snapshot.gateOwnerHistory
            assertEquals("history contains only the entry sample bucket",
                listOf(CoordinatedWriteKind.UNIFIED_REFRESH), history.map { it.kind })
            assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, history.single().samplePoint)
            assertTrue("whole wait is still bucketed under the initial owner", history.single().totalWaitMs >= 70L)
            val tasks = requireNotNull(snapshot.taskDiagnostics)
            val correlation = requireNotNull(tasks.slowestTaskCorrelation)
            assertEquals(CoordinatedWriteKind.UNIFIED_REFRESH, correlation.gateOwner)
            assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, correlation.samplePoint)
            assertTrue(tasks.slowestTaskGateWaitMs ?: 0L >= 70L)
            val report = RecorderLiveQueueDiagnosticsFormat.report(RecorderLiveQueueDiagnostics(
                current = RecorderGenerationQueueSample(
                    generationFingerprint = "0123456789abcdef", sampledAtMs = 1_800_000_000_000L,
                    queue = RecorderQueueDiagnostics.from(BoundedLiveWriteQueue(capacity = 4).snapshot()),
                    storePhases = snapshot, state = RecorderGenerationQueueSample.State.ACTIVE,
                ),
                staleCurrent = null, lastCompleted = null, lastEnded = null,
            ))
            assertTrue(report.contains("UNIFIED_REFRESH n=1"))
            assertFalse("actual later owner must not be invented as a history row",
                report.contains("FIT_IMPORT n="))
            assertFalse("actual later owner must not be invented as a history row",
                report.contains("ROLLUP n="))
            assertTrue(report.contains("Anfangssample beim Eintritt"))
            assertTrue(report.contains("Wechsel/Übergangszeit UNKNOWN"))
        } finally {
            releaseHolder.countDown()
            releaseFit.countDown()
            releaseRollup.countDown()
            writer.join(5_000)
            fit.join(5_000)
            rollup.join(5_000)
            holder.join(5_000)
        }
    }

    @Test fun scenarioCInitiallyFreeGateBecomesUnknownEntryBucketNotMissingNorMisattributed() {
        val tracker = tracker()
        val sampleTaken = CountDownLatch(1)
        val allowGateAttempt = CountDownLatch(1)
        val holderEntered = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val acquired = CountDownLatch(1)
        val failures = AtomicReference<Throwable?>(null)
        assertNull("gate must be free at initial sample", CirqaSqliteWriteGate.activeOwner())
        val writer = runTrackedGateWrite(
            tracker, CoordinatedWriteKind.RECORDER_EVENT,
            entered = acquired,
            beforeGate = {
                sampleTaken.countDown()
                allowGateAttempt.await(5, TimeUnit.SECONDS)
            },
        )
        writer.setUncaughtExceptionHandler { _, t -> failures.set(t) }
        writer.start()
        assertTrue(sampleTaken.await(2, TimeUnit.SECONDS))
        val holder = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.FIT_IMPORT) {
                    holderEntered.countDown()
                    releaseHolder.await(5, TimeUnit.SECONDS)
                }
            } catch (t: Throwable) {
                failures.compareAndSet(null, t)
            }
        }, "scenario-c-late-holder")
        holder.start()
        try {
            assertTrue(holderEntered.await(2, TimeUnit.SECONDS))
            allowGateAttempt.countDown()
            awaitQueued(writer)
            Thread.sleep(30)
            releaseHolder.countDown()
            assertTrue(acquired.await(2, TimeUnit.SECONDS))
            writer.join(5_000)
            holder.join(5_000)
            assertNull("worker failed: ${failures.get()}", failures.get())
            val snapshot = tracker.snapshot()
            val row = snapshot.gateOwnerHistory.single()
            assertNull("entry was observed without owner; never invent FIT_IMPORT", row.kind)
            assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, row.samplePoint)
            assertEquals(1L, row.waitCount)
            assertTrue("unknown bucket keeps the waited time instead of dropping it", row.totalWaitMs >= 20L)
            val tasks = requireNotNull(snapshot.taskDiagnostics)
            val last = requireNotNull(tasks.lastWaitCorrelation)
            assertNull("initial sample stays explicitly unknown", last.gateOwner)
            assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, last.samplePoint)
            val slowest = requireNotNull(tasks.slowestTaskCorrelation)
            assertNull(slowest.gateOwner)
            val report = RecorderLiveQueueDiagnosticsFormat.report(RecorderLiveQueueDiagnostics(
                current = RecorderGenerationQueueSample(
                    generationFingerprint = "0123456789abcdef", sampledAtMs = 1_800_000_000_000L,
                    queue = RecorderQueueDiagnostics.from(BoundedLiveWriteQueue(capacity = 4).snapshot()),
                    storePhases = snapshot, state = RecorderGenerationQueueSample.State.ACTIVE,
                ),
                staleCurrent = null, lastCompleted = null, lastEnded = null,
            ))
            assertTrue(report.contains("UNBEKANNT n=1"))
            assertTrue(report.contains("Gate-Eigentümer=UNBEKANNT"))
            assertTrue(report.contains("Anfangssample beim Eintritt"))
            assertFalse("late actual owner must not be claimed", report.contains("Gate-Eigentümer=FIT_IMPORT"))
        } finally {
            allowGateAttempt.countDown()
            releaseHolder.countDown()
            writer.join(5_000)
            holder.join(5_000)
        }
    }

    @Test
    fun scenarioDNestedGateShowsOnlyOutermostOperationClass() {
        val tracker = tracker()
        val nestedEntered = CountDownLatch(1)
        val releaseNested = CountDownLatch(1)
        val writerAcquired = CountDownLatch(1)
        val nestedOwnerSeen = AtomicReference<CoordinatedWriteKind?>(null)
        val failures = AtomicReference<Throwable?>(null)
        val holder = Thread({
            try {
                CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.UNIFIED_REFRESH) {
                    CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.FIT_IMPORT) {
                        nestedOwnerSeen.set(CirqaSqliteWriteGate.activeOwner())
                        nestedEntered.countDown()
                        releaseNested.await(5, TimeUnit.SECONDS)
                    }
                }
            } catch (t: Throwable) {
                failures.compareAndSet(null, t)
            }
        }, "scenario-d-nested-holder")
        holder.start()
        assertTrue(nestedEntered.await(2, TimeUnit.SECONDS))
        assertEquals("nested inner operation must not replace outer visible class",
            CoordinatedWriteKind.UNIFIED_REFRESH, nestedOwnerSeen.get())
        val writer = runTrackedGateWrite(tracker, CoordinatedWriteKind.RECORDER_EVENT, entered = writerAcquired)
        writer.start()
        try {
            awaitQueued(writer)
            Thread.sleep(15)
            releaseNested.countDown()
            assertTrue(writerAcquired.await(2, TimeUnit.SECONDS))
            writer.join(5_000)
            holder.join(5_000)
            assertNull("worker failed: ${failures.get()}", failures.get())
            val snapshot = tracker.snapshot()
            val history = snapshot.gateOwnerHistory
            assertEquals(listOf(CoordinatedWriteKind.UNIFIED_REFRESH), history.map { it.kind })
            assertEquals(RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL, history.single().samplePoint)
            assertFalse("inner FIT_IMPORT is not visible as a gate interval class",
                history.any { it.kind == CoordinatedWriteKind.FIT_IMPORT })
            assertTrue(snapshot.gateOwnerHistory.all {
                it.samplePoint == RecorderOwnerSamplePoint.WAIT_ENTRY_INITIAL
            })
            val report = RecorderLiveQueueDiagnosticsFormat.report(RecorderLiveQueueDiagnostics(
                current = RecorderGenerationQueueSample(
                    generationFingerprint = "0123456789abcdef", sampledAtMs = 1_800_000_000_000L,
                    queue = RecorderQueueDiagnostics.from(BoundedLiveWriteQueue(capacity = 4).snapshot()),
                    storePhases = snapshot, state = RecorderGenerationQueueSample.State.ACTIVE,
                ),
                staleCurrent = null, lastCompleted = null, lastEnded = null,
            ))
            assertTrue(report.contains("UNIFIED_REFRESH n=1"))
            assertFalse(report.contains("FIT_IMPORT n="))
            assertTrue(report.contains("Anfangssample beim Eintritt"))
            assertTrue(report.contains("KEINE Eigentümerintervalle"))
        } finally {
            releaseNested.countDown()
            writer.join(5_000)
            holder.join(5_000)
        }
    }
}

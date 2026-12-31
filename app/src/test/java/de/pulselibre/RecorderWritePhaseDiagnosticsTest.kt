package de.pulselibre

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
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
        repeat(2_000) {
            tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
            tracker.finishPhase()
        }
        tracker.reset()
        val threadId = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(threadId)
        repeat(100_000) {
            tracker.enter(RecorderWritePhase.WRITE_GATE_WAIT)
            tracker.finishPhase()
        }
        val allocated = bean.getThreadAllocatedBytes(threadId) - before
        println("RECORDER_PHASE_TRACKER_ALLOC per_100k_transition_pairs=${allocated}B")
        assertTrue("phase transitions must stay allocation-bounded (was ~90 MB per 100k pairs), got $allocated B",
            allocated < 1_000_000L)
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

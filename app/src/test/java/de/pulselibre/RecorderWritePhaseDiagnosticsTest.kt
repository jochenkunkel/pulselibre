package de.pulselibre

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
}

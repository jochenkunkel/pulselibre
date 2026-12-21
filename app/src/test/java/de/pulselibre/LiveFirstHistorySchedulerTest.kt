package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveFirstHistorySchedulerTest {
    @Test fun warmupStartsAtFirstValidSampleInsteadOfCycleOrConnectTime() {
        val scheduler = LiveFirstHistoryScheduler.begin(10_000L)
        assertTrue(scheduler.noteValidLiveSample(50_000L))
        assertEquals(LiveFirstHistoryScheduler.Stage.LIVE_WARMUP,
            scheduler.evaluate(129_999L).stage)
        assertEquals(1L, scheduler.evaluate(129_999L).nextCheckInMs)
        assertEquals(LiveFirstHistoryScheduler.Stage.READY_AFTER_LIVE,
            scheduler.evaluate(130_000L).stage)
    }

    @Test fun missingLiveSampleBecomesReadyAtBoundedTimeout() {
        val scheduler = LiveFirstHistoryScheduler.begin(5_000L)
        assertEquals(LiveFirstHistoryScheduler.Stage.WAITING_FOR_LIVE,
            scheduler.evaluate(64_999L).stage)
        assertEquals(LiveFirstHistoryScheduler.Stage.READY_AFTER_TIMEOUT,
            scheduler.evaluate(65_000L).stage)
    }

    @Test fun staleSampleIsIgnoredAndLateValidSampleStillGetsItsLiveWindow() {
        val scheduler = LiveFirstHistoryScheduler.begin(20_000L)
        assertFalse(scheduler.noteValidLiveSample(19_999L))
        assertEquals(LiveFirstHistoryScheduler.Stage.READY_AFTER_TIMEOUT,
            scheduler.evaluate(80_000L).stage)
        assertTrue(scheduler.noteValidLiveSample(81_000L))
        assertEquals(LiveFirstHistoryScheduler.Stage.LIVE_WARMUP,
            scheduler.evaluate(81_000L).stage)
    }

    @Test fun persistedLiveWindowSurvivesActivityRecreationAndClaimIsSingleFlight() {
        val first = LiveFirstHistoryScheduler.begin(100L)
        assertTrue(first.noteValidLiveSample(200L))
        val recreated = LiveFirstHistoryScheduler.restore(first.save(), 50_000L)!!
        assertEquals(LiveFirstHistoryScheduler.Stage.LIVE_WARMUP, recreated.evaluate(50_000L).stage)
        assertTrue(recreated.claimDispatch(80_200L))
        assertFalse(recreated.claimDispatch(80_200L))
        assertEquals(LiveFirstHistoryScheduler.Stage.DISPATCHED, recreated.evaluate(80_200L).stage)
    }

    @Test fun rebootedMonotonicClockInvalidatesSavedCycle() {
        val scheduler = LiveFirstHistoryScheduler.begin(900_000L)
        assertNull(LiveFirstHistoryScheduler.restore(scheduler.save(), 100L))
    }

    @Test fun temporaryTransportBlockerCanRetryWithoutResettingWarmup() {
        val scheduler = LiveFirstHistoryScheduler.begin(0L)
        scheduler.noteValidLiveSample(10L)
        assertTrue(scheduler.claimDispatch(80_010L))
        scheduler.releaseDispatchClaim()
        assertEquals(LiveFirstHistoryScheduler.Stage.READY_AFTER_LIVE,
            scheduler.evaluate(80_010L).stage)
        assertTrue(scheduler.claimDispatch(80_011L))
    }

    @Test fun acceptedHistoryReservationBlocksAutomaticRedispatchBeforeGattOpens() {
        assertTrue(LiveFirstHistoryScheduler.shouldWaitForTransport(
            reservationPending = true, transportBusy = false, liveRecorderAlive = true,
        ))
        assertTrue(LiveFirstHistoryScheduler.shouldWaitForTransport(
            reservationPending = true, transportBusy = true, liveRecorderAlive = true,
        ))
        assertFalse(LiveFirstHistoryScheduler.shouldWaitForTransport(
            reservationPending = false, transportBusy = true, liveRecorderAlive = true,
        )) // the current live recorder can be paused for a newly admitted history job.
        assertTrue(LiveFirstHistoryScheduler.shouldWaitForTransport(
            reservationPending = false, transportBusy = true, liveRecorderAlive = false,
        ))
    }
}

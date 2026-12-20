package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceStatusRefreshSchedulerTest {
    private class Clock(var elapsedMs: Long = 0L, var epochMs: Long = 1_700_000_000_000L) {
        fun advance(ms: Long) {
            elapsedMs += ms
            epochMs += ms
        }
    }

    @Test
    fun chargingPollsAfterThirtySecondsAndNormalAfterSixtySecondsFromSuccess() {
        val clock = Clock()
        val scheduler = DeviceStatusRefreshScheduler()

        assertTrue(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.VIEW_OPENED, clock.elapsedMs, null).start)
        val chargingStart = scheduler.onSuccess(true, clock.epochMs, clock.elapsedMs)
        assertFalse(chargingStart.chargingEnded)
        assertEquals(DeviceStatusPolicy.CHARGING_POLL_MS, chargingStart.delayMs)

        clock.advance(DeviceStatusPolicy.CHARGING_POLL_MS - 1L)
        assertFalse(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs).start)
        clock.advance(1L)
        assertTrue(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs).start)

        clock.advance(500L)
        val normalStart = scheduler.onSuccess(false, clock.epochMs, clock.elapsedMs)
        assertTrue(normalStart.chargingEnded)
        assertEquals(DeviceStatusPolicy.NORMAL_POLL_MS, normalStart.delayMs)
        assertEquals(DeviceStatusPolicy.NORMAL_POLL_MS, scheduler.nextDelayMs(clock.elapsedMs))
    }

    @Test
    fun foregroundAndReconnectAreImmediateOnlyWhenStatusIsStale() {
        val clock = Clock()
        val scheduler = DeviceStatusRefreshScheduler()
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.VIEW_OPENED, clock.elapsedMs, null)
        scheduler.onSuccess(false, clock.epochMs, clock.elapsedMs)

        clock.advance(DeviceStatusPolicy.STALE_AFTER_MS - 1L)
        assertFalse(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.FOREGROUND, clock.elapsedMs, clock.elapsedMs).start)
        clock.advance(1L)
        assertTrue(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.RECONNECT, clock.elapsedMs, clock.elapsedMs).start)
    }

    @Test
    fun failedAttemptKeepsSuccessfulReceiptTimeAndBacksOffBoundedly() {
        val clock = Clock()
        val scheduler = DeviceStatusRefreshScheduler()
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.VIEW_OPENED, 0L, null)
        scheduler.onSuccess(false, clock.epochMs, 0L)

        clock.advance(DeviceStatusPolicy.NORMAL_POLL_MS)
        assertTrue(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs).start)
        clock.advance(3_000L)
        val first = scheduler.onFailure(clock.elapsedMs)
        assertEquals(DeviceStatusPolicy.BASE_RETRY_MS, first.delayMs)
        assertEquals(clock.elapsedMs, scheduler.statusAgeMs(clock.epochMs))

        var expected = DeviceStatusPolicy.BASE_RETRY_MS
        repeat(7) {
            clock.advance(expected)
            assertTrue(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs).start)
            expected = (expected * 2L).coerceAtMost(DeviceStatusPolicy.MAX_RETRY_MS)
            assertEquals(expected, scheduler.onFailure(clock.elapsedMs).delayMs)
        }
        assertEquals(DeviceStatusPolicy.MAX_RETRY_MS, expected)
    }

    @Test
    fun concurrentTriggersNeverProduceTwoOverlappingQueries() {
        val clock = Clock()
        val scheduler = DeviceStatusRefreshScheduler()
        assertTrue(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.VIEW_OPENED, 0L, null).start)
        assertFalse(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.MANUAL, 1_000L, null).start)
        assertFalse(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.RECONNECT, 2_000L, null).start)

        clock.advance(2_000L)
        scheduler.onSuccess(true, clock.epochMs, clock.elapsedMs)
        clock.advance(DeviceStatusPolicy.CHARGING_POLL_MS - 1L)
        assertFalse(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs).start)
        clock.advance(1L)
        assertTrue(scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs).start)
    }

    @Test
    fun blockedStartAndLifecycleCancelDoNotClaimSuccess() {
        val clock = Clock()
        val scheduler = DeviceStatusRefreshScheduler()
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.VIEW_OPENED, 0L, null)
        val blocked = scheduler.onBlocked(1_000L)
        assertEquals(DeviceStatusPolicy.BASE_RETRY_MS, blocked.delayMs)
        assertNull(scheduler.statusAgeMs(clock.epochMs))

        clock.advance(DeviceStatusPolicy.BASE_RETRY_MS)
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, null)
        val cancelled = scheduler.onCancelled(clock.elapsedMs)
        assertEquals(DeviceStatusPolicy.BASE_RETRY_MS * 2L, cancelled.delayMs)
        assertNull(scheduler.statusAgeMs(clock.epochMs))
    }

    @Test
    fun chargingEndIsReportedOncePerConfirmedTransition() {
        val clock = Clock()
        val scheduler = DeviceStatusRefreshScheduler()
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.VIEW_OPENED, 0L, null)
        assertFalse(scheduler.onSuccess(true, clock.epochMs, 0L).chargingEnded)

        clock.advance(DeviceStatusPolicy.CHARGING_POLL_MS)
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs)
        assertTrue(scheduler.onSuccess(false, clock.epochMs, clock.elapsedMs).chargingEnded)

        clock.advance(DeviceStatusPolicy.NORMAL_POLL_MS)
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs)
        assertFalse(scheduler.onSuccess(false, clock.epochMs, clock.elapsedMs).chargingEnded)

        clock.advance(DeviceStatusPolicy.NORMAL_POLL_MS)
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs)
        assertFalse(scheduler.onSuccess(true, clock.epochMs, clock.elapsedMs).chargingEnded)

        clock.advance(DeviceStatusPolicy.CHARGING_POLL_MS)
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs)
        assertTrue(scheduler.onSuccess(false, clock.epochMs, clock.elapsedMs).chargingEnded)
    }

    @Test
    fun noChargingStatementKeepsThePreviousChargingState() {
        val clock = Clock()
        val scheduler = DeviceStatusRefreshScheduler()
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.VIEW_OPENED, 0L, null)
        scheduler.onSuccess(true, clock.epochMs, 0L)

        clock.advance(DeviceStatusPolicy.CHARGING_POLL_MS)
        scheduler.onTrigger(DeviceStatusRefreshScheduler.Trigger.PERIODIC, clock.elapsedMs, clock.elapsedMs)
        val noStatement = scheduler.onSuccess(null, clock.epochMs, clock.elapsedMs)
        assertFalse(noStatement.chargingEnded)
        assertEquals(DeviceStatusPolicy.CHARGING_POLL_MS, noStatement.delayMs)
    }
}

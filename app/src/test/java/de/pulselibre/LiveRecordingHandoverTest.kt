package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue

class LiveRecordingHandoverTest {
    private data class Scheduled(val atMs: Long, val order: Long, val action: () -> Unit)

    private class FakeClock {
        var nowMs = 0L
        private var nextOrder = 0L
        private val tasks = PriorityQueue<Scheduled>(compareBy<Scheduled> { it.atMs }.thenBy { it.order })
        fun schedule(delayMs: Long, action: () -> Unit) {
            tasks += Scheduled(nowMs + delayMs, nextOrder++, action)
        }
        fun advanceTo(targetMs: Long) {
            while (true) {
                val next = tasks.peek() ?: break
                if (next.atMs > targetMs) break
                tasks.remove()
                nowMs = next.atMs
                next.action()
            }
            nowMs = targetMs
        }
    }

    @Test fun liveIsRequestedImmediatelyAfterTransportOwnershipEndsAndSampleIsSeparate() {
        val clock = FakeClock()
        var bleOwned = true
        var transportEndedAt = -1L
        var liveRequestedAt = -1L
        var firstMeasurementAt = -1L
        var recordedRequestDelay = -1L
        var deferred = false
        val handover = LiveRecordingHandover(
            nowElapsedMs = { clock.nowMs },
            transportOwned = { bleOwned },
            canRequestLive = { true },
            schedule = clock::schedule,
            requestLive = { liveRequestedAt = clock.nowMs },
            defer = { deferred = true },
            onLiveRequested = { recordedRequestDelay = it },
            retryIntervalMs = 50L,
        )

        transportEndedAt = clock.nowMs
        handover.onTransportEnded()
        clock.advanceTo(350L)
        assertEquals(-1L, liveRequestedAt) // GATT owner is still closing; no overlapping BLE session.
        bleOwned = false // fake transport releases its lease after its close callback
        clock.advanceTo(400L)

        assertEquals(400L, liveRequestedAt)
        assertEquals(400L, recordedRequestDelay)
        assertEquals(400L, liveRequestedAt - transportEndedAt)
        assertEquals(-1L, firstMeasurementAt) // requesting realtime is not itself a measurement
        assertFalse(deferred)

        clock.advanceTo(637L)
        firstMeasurementAt = clock.nowMs // fake BLE emits a valid decoded reading later
        assertEquals(237L, firstMeasurementAt - liveRequestedAt)
        assertTrue(firstMeasurementAt > liveRequestedAt)
    }

    @Test fun liveFirstWindowThenHistoryTransportThenLiveHandoverIsSequential() {
        val clock = FakeClock()
        val scheduler = LiveFirstHistoryScheduler.begin(clock.nowMs)
        var bleOwned = false
        var historyStarts = 0
        var liveRequests = 0
        var firstNewSampleAt = -1L
        scheduler.noteValidLiveSample(10_000L)
        clock.advanceTo(89_999L)
        assertEquals(LiveFirstHistoryScheduler.Stage.LIVE_WARMUP, scheduler.evaluate(clock.nowMs).stage)
        clock.advanceTo(90_000L)
        assertTrue(scheduler.claimDispatch(clock.nowMs))
        bleOwned = true
        historyStarts++

        val historyEndedAt = 91_500L
        clock.advanceTo(historyEndedAt)
        val handover = LiveRecordingHandover(
            nowElapsedMs = { clock.nowMs },
            transportOwned = { bleOwned },
            canRequestLive = { true },
            schedule = clock::schedule,
            requestLive = { liveRequests++ },
            defer = { error("released fake transport must not defer") },
            retryIntervalMs = 50L,
        )
        handover.onTransportEnded()
        clock.advanceTo(historyEndedAt + 200L)
        assertEquals(0, liveRequests)
        bleOwned = false
        clock.advanceTo(historyEndedAt + 250L)

        assertEquals(1, historyStarts)
        assertEquals(1, liveRequests) // request followed the safe transport release
        assertEquals(historyEndedAt + 250L, clock.nowMs)
        assertEquals(-1L, firstNewSampleAt) // transport handover requested live, no reading has arrived yet
        clock.advanceTo(historyEndedAt + 410L)
        firstNewSampleAt = clock.nowMs
        assertEquals(160L, firstNewSampleAt - (historyEndedAt + 250L))
    }

    @Test fun lifecycleLossDefersInsteadOfStartingForegroundBleFromBackground() {
        var foreground = true
        var owned = true
        var deferred = false
        var liveRequests = 0
        val handover = LiveRecordingHandover(
            nowElapsedMs = { 10L },
            transportOwned = { owned },
            canRequestLive = { foreground },
            schedule = { _, _ -> error("background handover must not poll") },
            requestLive = { liveRequests++ },
            defer = { deferred = true },
        )
        foreground = false
        handover.onTransportEnded()
        owned = false
        assertTrue(deferred)
        assertEquals(0, liveRequests)
    }

    @Test fun retainedTransportOwnerTimesOutToDeferredResume() {
        val clock = FakeClock()
        var deferred = false
        var requests = 0
        val handover = LiveRecordingHandover(
            nowElapsedMs = { clock.nowMs },
            transportOwned = { true },
            canRequestLive = { true },
            schedule = clock::schedule,
            requestLive = { requests++ },
            defer = { deferred = true },
            maxWaitMs = 200L,
            retryIntervalMs = 50L,
        )
        handover.onTransportEnded()
        clock.advanceTo(199L)
        assertFalse(deferred)
        clock.advanceTo(200L)
        assertTrue(deferred)
        assertEquals(0, requests)
    }
}

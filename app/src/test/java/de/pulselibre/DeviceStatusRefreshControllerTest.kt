package de.pulselibre

import de.pulselibre.wearable.core.WearableSessionCoordinator
import de.pulselibre.wearable.core.metadata.DeviceMetadataFields
import de.pulselibre.wearable.core.metadata.DeviceMetadataSources
import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceStatusRefreshControllerTest {
    private class Clock(var elapsedMs: Long = 0L, var epochMs: Long = 1_700_000_000_000L) {
        fun advance(ms: Long) {
            elapsedMs += ms
            epochMs += ms
        }
    }

    private class Timer(private val clock: Clock) {
        private data class Task(val atMs: Long, val action: () -> Unit)
        private var task: Task? = null
        var cancelled = 0
            private set

        fun schedule(delayMs: Long, action: () -> Unit) {
            task = Task(clock.elapsedMs + delayMs, action)
        }

        fun cancel() {
            task = null
            cancelled++
        }

        fun runDue() {
            val current = task ?: return
            if (current.atMs > clock.elapsedMs) return
            task = null
            current.action()
        }

        fun hasPending(): Boolean = task != null
        fun nextDelayMs(): Long? = task?.atMs?.minus(clock.elapsedMs)
    }

    private fun gdiStatus(label: String, epochMs: Long): List<LiveDeviceMetadata> = listOf(
        LiveDeviceMetadata(
            DeviceMetadataFields.BATTERY_LEVEL, "70", "%",
            DeviceMetadataSources.GARMIN_GDI_STATUS, epochMs
        ),
        LiveDeviceMetadata(
            DeviceMetadataFields.BATTERY_STATUS, label, null,
            DeviceMetadataSources.GARMIN_GDI_STATUS, epochMs
        ),
    )

    private fun controller(
        clock: Clock,
        timer: Timer,
        mayProbe: () -> Boolean = { true },
        startProbe: () -> Unit = {},
        onChargingEnded: () -> Unit = {},
        statusAgeMs: () -> Long? = { null },
    ) = DeviceStatusRefreshController(
        nowElapsedMs = { clock.elapsedMs },
        nowEpochMs = { clock.epochMs },
        statusAgeMs = statusAgeMs,
        mayProbe = mayProbe,
        startProbe = startProbe,
        schedule = timer::schedule,
        cancelScheduled = timer::cancel,
        onChargingEnded = onChargingEnded,
    )

    @Test
    fun blockedTransportRetriesBoundedlyAndNeverStartsASecondSession() {
        val clock = Clock()
        val timer = Timer(clock)
        var allowed = false
        var starts = 0
        val refresh = controller(clock, timer, mayProbe = { allowed }, startProbe = { starts++ })

        refresh.viewOpened()
        assertEquals(0, starts)
        assertEquals(DeviceStatusPolicy.BASE_RETRY_MS, timer.nextDelayMs())

        clock.advance(DeviceStatusPolicy.BASE_RETRY_MS)
        timer.runDue()
        assertEquals(0, starts)

        allowed = true
        clock.advance(DeviceStatusPolicy.BASE_RETRY_MS * 2L)
        timer.runDue()
        assertEquals(1, starts)
        assertFalse(timer.hasPending())
    }

    @Test
    fun historyReservationDefersStatusAndChargeEndProbeUntilTransportIsAvailable() {
        val clock = Clock()
        val timer = Timer(clock)
        val coordinator = WearableSessionCoordinator
        val reservation = coordinator.reserve(WearableSessionCoordinator.JobKind.HISTORY)!!
        var probes = 0
        var liveResumes = 0
        val refresh = controller(
            clock,
            timer,
            mayProbe = coordinator::isAvailable,
            startProbe = { probes++ },
            onChargingEnded = { liveResumes++ },
        )

        try {
            refresh.viewOpened()
            refresh.manual()
            assertEquals(0, probes)
            assertEquals(0, liveResumes)
            assertTrue(timer.hasPending())

            clock.advance(DeviceStatusPolicy.BASE_RETRY_MS)
            timer.runDue()
            assertEquals(0, probes)
            assertEquals(0, liveResumes)

            coordinator.releaseReservation(reservation)
            clock.advance(DeviceStatusPolicy.BASE_RETRY_MS * 2L)
            timer.runDue()
            assertEquals(1, probes)
            assertEquals(0, liveResumes) // only a later observed charging transition may request live.
        } finally {
            coordinator.releaseReservation(reservation)
        }
    }

    @Test
    fun singleFlightIgnoresConcurrentTriggers() {
        val clock = Clock()
        val timer = Timer(clock)
        var starts = 0
        val refresh = controller(clock, timer, startProbe = { starts++ })

        refresh.viewOpened()
        refresh.manual()
        refresh.reconnect()
        assertEquals(1, starts)
    }

    @Test
    fun chargingEndCallsLiveResumeOnlyOncePerTransition() {
        val clock = Clock()
        val timer = Timer(clock)
        var resumes = 0
        val refresh = controller(clock, timer, onChargingEnded = { resumes++ })

        refresh.viewOpened()
        refresh.probeSucceeded(gdiStatus("CHARGING", clock.epochMs))
        assertEquals(0, resumes)
        assertEquals(DeviceStatusPolicy.CHARGING_POLL_MS, timer.nextDelayMs())

        clock.advance(DeviceStatusPolicy.CHARGING_POLL_MS)
        timer.runDue()
        refresh.probeSucceeded(gdiStatus("NORMAL", clock.epochMs))
        assertEquals(1, resumes)
        assertEquals(DeviceStatusPolicy.NORMAL_POLL_MS, timer.nextDelayMs())

        clock.advance(DeviceStatusPolicy.NORMAL_POLL_MS)
        timer.runDue()
        refresh.probeSucceeded(gdiStatus("NORMAL", clock.epochMs))
        assertEquals(1, resumes)

        clock.advance(DeviceStatusPolicy.NORMAL_POLL_MS)
        timer.runDue()
        refresh.probeSucceeded(gdiStatus("CHARGING", clock.epochMs))
        assertEquals(1, resumes)

        clock.advance(DeviceStatusPolicy.CHARGING_POLL_MS)
        timer.runDue()
        refresh.probeSucceeded(gdiStatus("NORMAL", clock.epochMs))
        assertEquals(2, resumes)
    }

    @Test
    fun failedProbeKeepsLastSuccessAndSchedulesBoundedRetry() {
        val clock = Clock()
        val timer = Timer(clock)
        val refresh = controller(clock, timer)

        refresh.viewOpened()
        refresh.probeSucceeded(gdiStatus("NORMAL", clock.epochMs))
        clock.advance(DeviceStatusPolicy.NORMAL_POLL_MS)
        timer.runDue()
        refresh.probeFailed()

        assertEquals(DeviceStatusPolicy.BASE_RETRY_MS, timer.nextDelayMs())
    }

    @Test
    fun lifecycleStopCancelsThePendingTimer() {
        val clock = Clock()
        val timer = Timer(clock)
        val refresh = controller(clock, timer)

        refresh.viewOpened()
        refresh.probeSucceeded(gdiStatus("NORMAL", clock.epochMs))
        assertTrue(timer.hasPending())

        refresh.stopped()
        assertFalse(timer.hasPending())
        assertTrue(timer.cancelled > 0)
    }
}

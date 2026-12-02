package de.pulselibre

import de.pulselibre.ui.main.MainHeaderWearStateController
import org.junit.Assert.assertEquals
import org.junit.Test

class MainHeaderWearStateControllerTest {
    @Test
    fun keepsLastClearWearStateDuringShortEvidenceGaps() {
        val controller = MainHeaderWearStateController()
        val now = 1_000_000L

        assertEquals(
            WearState.WORN,
            controller.resolve(
                online = true,
                inputs = WearableStatusReader.Inputs(RespirationSample(now, 15.0), null),
                nowMs = now,
                noPulse = false,
                onOffWristProbeDue = {}
            )
        )
        assertEquals(
            WearState.WORN,
            controller.resolve(
                online = true,
                inputs = null,
                nowMs = now + 1_000L,
                noPulse = false,
                onOffWristProbeDue = {}
            )
        )
        assertEquals(
            WearState.UNKNOWN,
            controller.resolve(
                online = true,
                inputs = null,
                nowMs = now + WearableStatus.STICKY_MS + 1L,
                noPulse = false,
                onOffWristProbeDue = {}
            )
        )
    }

    @Test
    fun requestsOffWristProbeImmediatelyAndAtFiveMinuteIntervals() {
        val controller = MainHeaderWearStateController()
        val now = 1_000_000L
        val offWrist = WearableStatusReader.Inputs(RespirationSample(now, WearableStatus.OFF_WRIST_CODE), null)
        var probeCount = 0

        fun resolve(at: Long) = controller.resolve(
            online = true,
            inputs = offWrist.copy(respiration = RespirationSample(at, WearableStatus.OFF_WRIST_CODE)),
            nowMs = at,
            noPulse = false
        ) { probeCount++ }

        assertEquals(WearState.NOT_WORN, resolve(now))
        assertEquals(1, probeCount)
        resolve(now + 5 * 60_000L - 1L)
        assertEquals(1, probeCount)
        resolve(now + 5 * 60_000L)
        assertEquals(2, probeCount)
    }
}

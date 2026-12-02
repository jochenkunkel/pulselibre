package de.pulselibre.ui.main

import de.pulselibre.WearState
import de.pulselibre.WearableStatus
import de.pulselibre.WearableStatusReader

/** Resolves the header wear indicator and throttles the off-wrist device-status probe. */
internal class MainHeaderWearStateController {
    private var lastOffWristProbeAt = 0L
    private var lastClearWear: WearState? = null
    private var lastClearWearAt = 0L

    fun resolve(
        online: Boolean,
        inputs: WearableStatusReader.Inputs?,
        nowMs: Long,
        noPulse: Boolean,
        onOffWristProbeDue: () -> Unit
    ): WearState {
        val pulseFresh = inputs?.lastPulseMs?.let { nowMs - it in 0..WearableStatus.PULSE_FRESH_MS } == true
        val raw = WearableStatus.state(online, inputs?.respiration, nowMs, noPulse, pulseFresh)
        if (raw == WearState.WORN || raw == WearState.NOT_WORN) {
            lastClearWear = raw
            lastClearWearAt = nowMs
        }
        if (raw == WearState.NOT_WORN && nowMs - lastOffWristProbeAt >= OFF_WRIST_PROBE_MS) {
            lastOffWristProbeAt = nowMs
            onOffWristProbeDue()
        }
        return WearableStatus.stable(raw, lastClearWear, lastClearWearAt, nowMs)
    }

    private companion object {
        const val OFF_WRIST_PROBE_MS = 5 * 60_000L
    }
}

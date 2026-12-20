package de.pulselibre

import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

internal object DeviceStatusObservation {
    fun charging(values: List<LiveDeviceMetadata>): Boolean? {
        val reading = DeviceMetadataFormat.batteryReading(values) ?: return null
        return when {
            DeviceMetadataFormat.isCharging(reading.statusLabel) ||
                DeviceMetadataFormat.chargingFromFitCode(reading.statusCode) -> true
            reading.statusLabel != null || reading.statusCode != null -> false
            else -> null
        }
    }

    fun hasStatus(values: List<LiveDeviceMetadata>): Boolean = charging(values) != null
}

internal class DeviceStatusRefreshController(
    private val nowElapsedMs: () -> Long,
    private val nowEpochMs: () -> Long,
    private val statusAgeMs: () -> Long?,
    private val mayProbe: () -> Boolean,
    private val startProbe: () -> Unit,
    private val schedule: (Long, () -> Unit) -> Unit,
    private val cancelScheduled: () -> Unit,
    private val onChargingEnded: () -> Unit = {},
    private val scheduler: DeviceStatusRefreshScheduler = DeviceStatusRefreshScheduler(),
) {
    private val periodicAction: () -> Unit = { refresh(DeviceStatusRefreshScheduler.Trigger.PERIODIC) }

    fun viewOpened() = refresh(DeviceStatusRefreshScheduler.Trigger.VIEW_OPENED)

    fun foreground() = refresh(DeviceStatusRefreshScheduler.Trigger.FOREGROUND)

    fun reconnect() = refresh(DeviceStatusRefreshScheduler.Trigger.RECONNECT)

    fun manual() = refresh(DeviceStatusRefreshScheduler.Trigger.MANUAL)

    fun periodic() = periodicAction()

    fun probeSucceeded(values: List<LiveDeviceMetadata>) {
        val decision = scheduler.onSuccess(
            DeviceStatusObservation.charging(values),
            nowEpochMs(),
            nowElapsedMs(),
        )
        if (decision.chargingEnded) onChargingEnded()
        apply(decision)
    }

    fun probeFinished(values: List<LiveDeviceMetadata>) {
        if (DeviceStatusObservation.hasStatus(values)) probeSucceeded(values) else probeFailed()
    }

    fun probeFailed() = apply(scheduler.onFailure(nowElapsedMs()))

    fun unavailable() = apply(scheduler.onBlocked(nowElapsedMs()))

    fun stopped() {
        cancelScheduled()
        scheduler.onStopped()
    }

    private fun refresh(trigger: DeviceStatusRefreshScheduler.Trigger) {
        val decision = scheduler.onTrigger(trigger, nowElapsedMs(), statusAgeMs())
        if (!decision.start) {
            apply(decision)
            return
        }
        cancelScheduled()
        if (!mayProbe()) {
            unavailable()
            return
        }
        try {
            startProbe()
        } catch (_: Exception) {
            probeFailed()
        }
    }

    private fun apply(decision: DeviceStatusRefreshScheduler.Decision) {
        val delay = decision.delayMs
        if (delay == null) cancelScheduled() else scheduleTimer(delay)
    }

    private fun scheduleTimer(delayMs: Long) {
        cancelScheduled()
        schedule(delayMs, periodicAction)
    }
}

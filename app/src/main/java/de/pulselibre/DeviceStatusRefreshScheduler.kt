package de.pulselibre

internal class DeviceStatusRefreshScheduler(
    private val policy: DeviceStatusPolicy = DeviceStatusPolicy(),
) {
    enum class Trigger { VIEW_OPENED, FOREGROUND, RECONNECT, MANUAL, PERIODIC }

    data class Decision(
        val start: Boolean = false,
        val delayMs: Long? = null,
        val chargingEnded: Boolean = false,
    )

    private var charging: Boolean? = null
    private var lastSuccessEpochMs: Long? = null
    private var nextDueAtElapsedMs: Long? = null
    private var failedAttempts = 0
    private var inFlight = false
    private var pending = false

    fun onTrigger(trigger: Trigger, nowElapsedMs: Long, statusAgeMs: Long?): Decision {
        if (inFlight) {
            pending = true
            return Decision()
        }
        if (!isDue(nowElapsedMs, statusAgeMs) && trigger != Trigger.MANUAL) {
            return Decision(delayMs = nextDelayMs(nowElapsedMs))
        }
        inFlight = true
        pending = false
        nextDueAtElapsedMs = null
        return Decision(start = true)
    }

    fun onSuccess(chargingNow: Boolean?, receivedAtEpochMs: Long, nowElapsedMs: Long): Decision {
        val chargingEnded = charging == true && chargingNow == false
        if (chargingNow != null) charging = chargingNow
        lastSuccessEpochMs = receivedAtEpochMs
        failedAttempts = 0
        inFlight = false
        pending = false
        nextDueAtElapsedMs = nowElapsedMs + policy.pollMs(charging)
        return Decision(delayMs = nextDelayMs(nowElapsedMs), chargingEnded = chargingEnded)
    }

    fun onFailure(nowElapsedMs: Long): Decision = unsuccessful(nowElapsedMs)

    fun onBlocked(nowElapsedMs: Long): Decision = unsuccessful(nowElapsedMs)

    fun onCancelled(nowElapsedMs: Long): Decision = unsuccessful(nowElapsedMs)

    fun onStopped(): Decision {
        inFlight = false
        pending = false
        nextDueAtElapsedMs = null
        return Decision()
    }

    fun statusAgeMs(nowEpochMs: Long): Long? =
        lastSuccessEpochMs?.let { (nowEpochMs - it).coerceAtLeast(0L) }

    fun nextDelayMs(nowElapsedMs: Long): Long? =
        nextDueAtElapsedMs?.minus(nowElapsedMs)?.coerceAtLeast(0L)

    private fun unsuccessful(nowElapsedMs: Long): Decision {
        failedAttempts++
        inFlight = false
        pending = false
        nextDueAtElapsedMs = nowElapsedMs + policy.retryMs(failedAttempts)
        return Decision(delayMs = nextDelayMs(nowElapsedMs))
    }

    private fun isDue(nowElapsedMs: Long, statusAgeMs: Long?): Boolean {
        val dueAt = nextDueAtElapsedMs
        return (dueAt != null && nowElapsedMs >= dueAt) ||
            statusAgeMs == null || statusAgeMs >= policy.staleAfterMs
    }
}

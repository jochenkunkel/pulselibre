package de.pulselibre

internal data class DeviceStatusPolicy(
    val chargingPollMs: Long = CHARGING_POLL_MS,
    val normalPollMs: Long = NORMAL_POLL_MS,
    val staleAfterMs: Long = STALE_AFTER_MS,
    val maxRetryMs: Long = MAX_RETRY_MS,
    val baseRetryMs: Long = BASE_RETRY_MS,
) {
    init {
        require(chargingPollMs > 0L)
        require(normalPollMs > 0L)
        require(staleAfterMs > 0L)
        require(maxRetryMs > 0L)
        require(baseRetryMs > 0L)
        require(baseRetryMs <= maxRetryMs)
    }

    fun pollMs(charging: Boolean?): Long = if (charging == true) chargingPollMs else normalPollMs

    fun retryMs(failedAttempts: Int): Long {
        require(failedAttempts > 0)
        var delay = baseRetryMs
        var remaining = failedAttempts - 1
        while (remaining > 0 && delay < maxRetryMs) {
            delay = minOf(maxRetryMs, delay * 2L)
            remaining--
        }
        return minOf(delay, maxRetryMs)
    }

    companion object {
        const val CHARGING_POLL_MS = 30_000L
        const val NORMAL_POLL_MS = 60_000L
        const val STALE_AFTER_MS = 60_000L
        const val MAX_RETRY_MS = 300_000L
        const val BASE_RETRY_MS = 5_000L
    }
}

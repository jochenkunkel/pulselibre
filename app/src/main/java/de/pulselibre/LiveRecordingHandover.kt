package de.pulselibre

/** Waits for the existing BLE owner to release GATT before requesting live collection again. */
internal class LiveRecordingHandover(
    private val nowElapsedMs: () -> Long,
    private val transportOwned: () -> Boolean,
    private val canRequestLive: () -> Boolean,
    private val schedule: (delayMs: Long, action: () -> Unit) -> Unit,
    private val requestLive: () -> Unit,
    private val defer: () -> Unit,
    private val onLiveRequested: (transportEndToRequestDelayMs: Long) -> Unit = {},
    private val maxWaitMs: Long = 20_000L,
    private val retryIntervalMs: Long = 50L,
) {
    private var transportEndedAtElapsedMs: Long? = null
    private var completed = false

    init {
        require(maxWaitMs > 0L)
        require(retryIntervalMs > 0L)
    }

    fun onTransportEnded() {
        if (transportEndedAtElapsedMs != null) return
        transportEndedAtElapsedMs = nowElapsedMs()
        attempt()
    }

    fun cancelAndDefer() {
        if (completed) return
        completed = true
        defer()
    }

    private fun attempt() {
        if (completed) return
        val endedAt = transportEndedAtElapsedMs ?: return
        val now = nowElapsedMs()
        if (!canRequestLive()) {
            completed = true
            defer()
            return
        }
        if (!transportOwned()) {
            completed = true
            requestLive()
            onLiveRequested((now - endedAt).coerceAtLeast(0L))
            return
        }
        val remaining = maxWaitMs - (now - endedAt)
        if (remaining <= 0L) {
            completed = true
            defer()
            return
        }
        schedule(minOf(retryIntervalMs, remaining)) { attempt() }
    }
}

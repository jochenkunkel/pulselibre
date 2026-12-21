package de.pulselibre

/** Monotonic, deterministic policy for delaying automatic history until live has had a bounded first chance. */
internal class LiveFirstHistoryScheduler private constructor(
    val cycleStartedAtElapsedMs: Long,
    private var firstLiveSampleAtElapsedMs: Long?,
    private var dispatched: Boolean = false,
) {
    enum class Stage { WAITING_FOR_LIVE, LIVE_WARMUP, READY_AFTER_LIVE, READY_AFTER_TIMEOUT, DISPATCHED }
    data class Evaluation(val stage: Stage, val nextCheckInMs: Long?)
    data class Saved(val cycleStartedAtElapsedMs: Long, val firstLiveSampleAtElapsedMs: Long?)

    init {
        require(cycleStartedAtElapsedMs >= 0L)
        val firstSample = firstLiveSampleAtElapsedMs
        require(firstSample == null || firstSample >= cycleStartedAtElapsedMs)
    }

    fun noteValidLiveSample(sampleAtElapsedMs: Long): Boolean {
        if (dispatched || firstLiveSampleAtElapsedMs != null || sampleAtElapsedMs < cycleStartedAtElapsedMs) return false
        firstLiveSampleAtElapsedMs = sampleAtElapsedMs
        return true
    }

    fun evaluate(nowElapsedMs: Long): Evaluation {
        require(nowElapsedMs >= cycleStartedAtElapsedMs)
        if (dispatched) return Evaluation(Stage.DISPATCHED, null)
        val firstSample = firstLiveSampleAtElapsedMs
        if (firstSample != null) {
            val remaining = (LIVE_WARMUP_MS - (nowElapsedMs - firstSample)).coerceAtLeast(0L)
            return if (remaining == 0L) Evaluation(Stage.READY_AFTER_LIVE, 0L)
            else Evaluation(Stage.LIVE_WARMUP, remaining)
        }
        val remaining = (NO_SAMPLE_TIMEOUT_MS - (nowElapsedMs - cycleStartedAtElapsedMs)).coerceAtLeast(0L)
        return if (remaining == 0L) Evaluation(Stage.READY_AFTER_TIMEOUT, 0L)
        else Evaluation(Stage.WAITING_FOR_LIVE, remaining)
    }

    fun claimDispatch(nowElapsedMs: Long): Boolean {
        val ready = evaluate(nowElapsedMs).stage in setOf(Stage.READY_AFTER_LIVE, Stage.READY_AFTER_TIMEOUT)
        if (!ready || dispatched) return false
        dispatched = true
        return true
    }

    /** A temporary owner/permission/foreground blocker releases the claim without resetting the live interval. */
    fun releaseDispatchClaim() { dispatched = false }

    fun save(): Saved = Saved(cycleStartedAtElapsedMs, firstLiveSampleAtElapsedMs)

    companion object {
        const val LIVE_WARMUP_MS = 80_000L
        const val NO_SAMPLE_TIMEOUT_MS = 60_000L

        /** A pending job already owns admission, even before GATT opens; a live owner alone is pausable for history. */
        fun shouldWaitForTransport(reservationPending: Boolean, transportBusy: Boolean, liveRecorderAlive: Boolean): Boolean =
            reservationPending || (transportBusy && !liveRecorderAlive)

        fun begin(nowElapsedMs: Long): LiveFirstHistoryScheduler =
            LiveFirstHistoryScheduler(nowElapsedMs, null)

        fun restore(saved: Saved, nowElapsedMs: Long): LiveFirstHistoryScheduler? {
            if (saved.cycleStartedAtElapsedMs > nowElapsedMs) return null // monotonic clock reset after reboot
            if (saved.firstLiveSampleAtElapsedMs != null &&
                saved.firstLiveSampleAtElapsedMs !in saved.cycleStartedAtElapsedMs..nowElapsedMs
            ) return null
            return LiveFirstHistoryScheduler(saved.cycleStartedAtElapsedMs, saved.firstLiveSampleAtElapsedMs)
        }
    }
}

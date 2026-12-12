package de.pulselibre

/**
 * #1149: on the S25 every nightly attempt (02:00, +15, +30, +60 min) met a running band
 * history download and gave up within milliseconds. The backup now waits a bounded time for
 * the session to become free and then holds it, so no download starts halfway through.
 */
internal object BackupSessionWait {
    const val MAX_WAIT_MS = 4 * 60_000L
    const val POLL_MS = 5_000L

    /** Returns true once [tryAcquire] succeeded; false after [maxWaitMs] or when [stopped]. */
    fun acquire(
        tryAcquire: () -> Boolean,
        stopped: () -> Boolean,
        nowMs: () -> Long = System::currentTimeMillis,
        sleep: (Long) -> Unit = Thread::sleep,
        maxWaitMs: Long = MAX_WAIT_MS,
        pollMs: Long = POLL_MS,
    ): Boolean {
        val deadline = nowMs() + maxWaitMs
        while (true) {
            if (stopped()) return false
            if (tryAcquire()) return true
            if (nowMs() >= deadline) return false
            sleep(pollMs)
        }
    }
}

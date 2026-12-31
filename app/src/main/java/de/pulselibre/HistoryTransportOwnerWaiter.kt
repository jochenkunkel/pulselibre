package de.pulselibre

import de.pulselibre.wearable.core.WearableSessionCoordinator

/**
 * Bounded wait for an already active non-live BLE transport owner while this history request keeps its
 * reservation. The coordinator waiter and the timeout are one-shot: whichever settles first wins, cancels the
 * other path when possible, and prevents a late owner release from resuming an abandoned history attempt.
 */
internal class HistoryTransportOwnerWaiter(
    private val timeoutMs: Long,
    private val scheduleTimeout: (delayMs: Long, action: () -> Unit) -> () -> Unit,
) {
    init {
        require(timeoutMs > 0L) { "History transport timeout must be positive" }
    }

    fun awaitOwnerRelease(
        reservation: WearableSessionCoordinator.Reservation,
        onReleased: () -> Unit,
        onTimeout: () -> Unit,
    ): WearableSessionCoordinator.ReservationReadiness {
        val lock = Any()
        var settled = false
        var timeoutCancel: (() -> Unit)? = null

        fun settle(cancelTimer: Boolean): Boolean {
            val cancel = synchronized(lock) {
                if (settled) return false
                settled = true
                if (cancelTimer) timeoutCancel else null
            }
            cancel?.invoke()
            return true
        }

        val readiness = WearableSessionCoordinator.whenReservationOwnerReleased(reservation) {
            if (settle(cancelTimer = true)) onReleased()
        }
        if (readiness == WearableSessionCoordinator.ReservationReadiness.WAITING) {
            val cancel = scheduleTimeout(timeoutMs) {
                if (settle(cancelTimer = false)) onTimeout()
            }
            val cancelNow = synchronized(lock) {
                if (settled) true else {
                    timeoutCancel = cancel
                    false
                }
            }
            if (cancelNow) cancel()
        }
        return readiness
    }
}

package de.pulselibre.wearable.cirqa.protocol

/**
 * Bounds product ItemList continuation: follow session cursors normally and
 * follow a repeated separate transaction token only a small, fixed number of
 * times per user sync.
 *
 * Repeated transaction follow-ups are capped at a small, fixed count per sync.
 * This bounds empty-page traversal and avoids unbounded requests while still
 * allowing a later transaction page to contain items.
 *
 * This policy does not imply complete device-history coverage. A pending
 * transaction after the bounded follow-ups remains explicitly incomplete.
 */
class CirqaItemListContinuationPolicy(
    private val maxTransactionFollowups: Int = CONNECT_OBSERVED_TRANSACTION_FOLLOWUPS
) {
    sealed interface Decision {
        data class SessionPage(val sessionId: Long) : Decision
        data class TransactionFollowup(val transactionId: Long) : Decision
        data object Complete : Decision
        data object TransactionLimitReached : Decision
    }

    var transactionFollowups: Int = 0
        private set

    init {
        require(maxTransactionFollowups >= 0)
    }

    fun next(sessionId: Long?, nextTransactionId: Long?): Decision {
        if (sessionId != null) return Decision.SessionPage(sessionId)
        if (nextTransactionId == null) return Decision.Complete
        if (transactionFollowups >= maxTransactionFollowups) {
            return Decision.TransactionLimitReached
        }
        return Decision.TransactionFollowup(nextTransactionId)
    }

    fun recordTransactionFollowupSent(): Boolean {
        if (transactionFollowups >= maxTransactionFollowups) return false
        transactionFollowups++
        return true
    }

    fun reset() {
        transactionFollowups = 0
    }

    companion object {
        /** Maximum transaction follow-ups allowed per sync. */
        const val CONNECT_OBSERVED_TRANSACTION_FOLLOWUPS = 3
    }
}

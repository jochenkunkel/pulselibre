package de.pulselibre.wearable.cirqa.protocol

/**
 * Bounds product ItemList continuation: follow session cursors normally and
 * follow a separate transaction token until three consecutive successful
 * empty responses or the total per-sync request budget is exhausted.
 *
 * Empty responses do not consume the useful-page budget. A populated response
 * resets the empty streak, so a later transaction page is never skipped just
 * because earlier requests were empty. The total request cap bounds a device
 * that advertises a token forever.
 *
 * This policy does not imply complete device-history coverage. A pending
 * transaction after the bounded follow-ups remains explicitly incomplete.
 */
class CirqaItemListContinuationPolicy(
    private val maxTransactionFollowups: Int = MAX_TRANSACTION_FOLLOWUPS,
    private val emptyResponseLimit: Int = CONSECUTIVE_EMPTY_TRANSACTION_RESPONSES
) {
    sealed interface Decision {
        data class SessionPage(val sessionId: Long) : Decision
        data class TransactionFollowup(val transactionId: Long) : Decision
        data object Complete : Decision
        data object TransactionLimitReached : Decision
    }

    var transactionFollowups: Int = 0
        private set
    var consecutiveEmptyResponses: Int = 0
        private set

    init {
        require(maxTransactionFollowups >= 0)
        require(emptyResponseLimit > 0)
    }

    fun next(sessionId: Long?, nextTransactionId: Long?): Decision {
        if (sessionId != null) return Decision.SessionPage(sessionId)
        if (nextTransactionId == null) return Decision.Complete
        if (consecutiveEmptyResponses >= emptyResponseLimit || transactionFollowups >= maxTransactionFollowups) {
            return Decision.TransactionLimitReached
        }
        return Decision.TransactionFollowup(nextTransactionId)
    }

    fun recordTransactionFollowupSent(): Boolean {
        if (transactionFollowups >= maxTransactionFollowups) return false
        transactionFollowups++
        return true
    }

    /** Record a successful ItemList response after parsing; empty session pages do not end a listing. */
    fun recordPageResponse(itemCount: Int, hasSessionCursor: Boolean) {
        require(itemCount >= 0)
        when {
            itemCount > 0 -> consecutiveEmptyResponses = 0
            !hasSessionCursor -> consecutiveEmptyResponses++
        }
    }

    val stoppedAfterEmptyResponses: Boolean
        get() = consecutiveEmptyResponses >= emptyResponseLimit

    fun reset() {
        transactionFollowups = 0
        consecutiveEmptyResponses = 0
    }

    companion object {
        /** Match the observed client stop condition after three consecutive empty transaction pages. */
        const val CONSECUTIVE_EMPTY_TRANSACTION_RESPONSES = 3

        /** Total transaction requests stay inside the 64-response product page budget. */
        const val MAX_TRANSACTION_FOLLOWUPS = 63
    }
}

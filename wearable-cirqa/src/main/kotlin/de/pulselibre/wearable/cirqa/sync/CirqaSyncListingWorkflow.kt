package de.pulselibre.wearable.cirqa.sync

import de.pulselibre.wearable.cirqa.protocol.CirqaItemListContinuationPolicy
import de.pulselibre.wearable.cirqa.protocol.CirqaSyntheticDownloadLimits

/** Decides whether a historical sync may request another FileAccess ItemList page. */
class CirqaSyncListingWorkflow(
    private val continuation: CirqaItemListContinuationPolicy = CirqaItemListContinuationPolicy(),
) {
    sealed class Decision {
        data class SessionPage(val sessionId: Long) : Decision()
        data class TransactionFollowup(val transactionId: Long) : Decision()
        object Complete : Decision()
        object DownloadBudgetExhausted : Decision()
        object PageLimitReached : Decision()
        data class TransactionLimitReached(val emptyResponseBudgetReached: Boolean) : Decision()
    }

    val transactionFollowups: Int get() = continuation.transactionFollowups
    val stoppedAfterEmptyTransactionResponses: Boolean get() = continuation.stoppedAfterEmptyResponses

    fun recordPageResponse(itemCount: Int, hasSessionCursor: Boolean) =
        continuation.recordPageResponse(itemCount, hasSessionCursor)

    fun next(
        sessionId: Long?,
        nextTransactionId: Long?,
        acceptedFiles: Int,
        acceptedBytes: Long,
        pagesRead: Int,
    ): Decision {
        if (acceptedFiles >= CirqaSyntheticDownloadLimits.MAX_FILES ||
            acceptedBytes >= CirqaSyntheticDownloadLimits.MAX_TOTAL_BYTES
        ) return Decision.DownloadBudgetExhausted
        if (pagesRead >= MAX_ITEM_LIST_PAGES) return Decision.PageLimitReached
        return when (val next = continuation.next(sessionId, nextTransactionId)) {
            is CirqaItemListContinuationPolicy.Decision.SessionPage -> Decision.SessionPage(next.sessionId)
            is CirqaItemListContinuationPolicy.Decision.TransactionFollowup ->
                Decision.TransactionFollowup(next.transactionId)
            CirqaItemListContinuationPolicy.Decision.Complete -> Decision.Complete
            CirqaItemListContinuationPolicy.Decision.TransactionLimitReached ->
                Decision.TransactionLimitReached(
                    stoppedAfterEmptyTransactionResponses
                )
        }
    }

    fun recordTransactionFollowupSent(): Boolean = continuation.recordTransactionFollowupSent()

    fun reset() = continuation.reset()

    companion object {
        const val MAX_ITEM_LIST_PAGES = 64
    }
}

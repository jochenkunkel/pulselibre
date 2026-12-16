package de.pulselibre.wearable.cirqa.sync

import de.pulselibre.wearable.cirqa.protocol.CirqaSyntheticDownloadLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaSyncListingWorkflowTest {
    @Test fun followsSessionPagesAndStopsAfterThreeConsecutiveEmptyTransactionResponses() {
        val workflow = CirqaSyncListingWorkflow()
        assertEquals(CirqaSyncListingWorkflow.Decision.SessionPage(7),
            workflow.next(7, 9, 0, 0, 1))
        val responses = listOf(1, 0, 0, 0)
        responses.forEachIndexed { i, responseItems ->
            assertEquals(CirqaSyncListingWorkflow.Decision.TransactionFollowup(9),
                workflow.next(null, 9, 0, 0, i + 1))
            assertTrue(workflow.recordTransactionFollowupSent())
            workflow.recordPageResponse(responseItems, hasSessionCursor = false)
        }
        assertEquals(CirqaSyncListingWorkflow.Decision.TransactionLimitReached(emptyResponseBudgetReached = true),
            workflow.next(null, 9, 0, 0, 5))
        assertEquals(4, workflow.transactionFollowups)
    }

    @Test fun populatedTransactionPageDoesNotConsumeTheEmptyTerminationBudget() {
        val workflow = CirqaSyncListingWorkflow()
        repeat(3) { i ->
            assertEquals(CirqaSyncListingWorkflow.Decision.TransactionFollowup(9),
                workflow.next(null, 9, 0, 0, i + 1))
            assertTrue(workflow.recordTransactionFollowupSent())
            workflow.recordPageResponse(1, hasSessionCursor = false)
        }
        assertEquals(CirqaSyncListingWorkflow.Decision.TransactionFollowup(9),
            workflow.next(null, 9, 0, 0, 4))
    }

    @Test fun stopsWhenFileOrPageBudgetIsReached() {
        val workflow = CirqaSyncListingWorkflow()
        assertEquals(CirqaSyncListingWorkflow.Decision.DownloadBudgetExhausted,
            workflow.next(null, null, CirqaSyntheticDownloadLimits.MAX_FILES, 0, 0))
        assertEquals(CirqaSyncListingWorkflow.Decision.DownloadBudgetExhausted,
            workflow.next(null, null, 0, CirqaSyntheticDownloadLimits.MAX_TOTAL_BYTES, 0))
        assertEquals(CirqaSyncListingWorkflow.Decision.PageLimitReached,
            workflow.next(null, null, 0, 0, CirqaSyncListingWorkflow.MAX_ITEM_LIST_PAGES))
    }

    @Test fun resetsTransactionFollowupBudget() {
        val workflow = CirqaSyncListingWorkflow()
        repeat(3) {
            workflow.next(null, 4, 0, 0, it)
            workflow.recordTransactionFollowupSent()
        }
        workflow.reset()
        assertEquals(CirqaSyncListingWorkflow.Decision.TransactionFollowup(4),
            workflow.next(null, 4, 0, 0, 1))
    }
}

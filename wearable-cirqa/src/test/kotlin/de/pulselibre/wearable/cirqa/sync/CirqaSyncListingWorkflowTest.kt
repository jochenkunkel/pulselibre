package de.pulselibre.wearable.cirqa.sync

import de.pulselibre.wearable.cirqa.protocol.CirqaSyntheticDownloadLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaSyncListingWorkflowTest {
    @Test fun followsSessionPagesAndCapsSeparateTransactionRequests() {
        val workflow = CirqaSyncListingWorkflow()
        assertEquals(CirqaSyncListingWorkflow.Decision.SessionPage(7),
            workflow.next(7, 9, 0, 0, 1, null))
        repeat(3) { i ->
            assertEquals(CirqaSyncListingWorkflow.Decision.TransactionFollowup(9),
                workflow.next(null, 9, 0, 0, i + 1, null))
            assertTrue(workflow.recordTransactionFollowupSent())
        }
        assertEquals(CirqaSyncListingWorkflow.Decision.TransactionLimitReached(true),
            workflow.next(null, 9, 0, 0, 4, 0))
        assertEquals(CirqaSyncListingWorkflow.Decision.TransactionLimitReached(false),
            workflow.next(null, 9, 0, 0, 4, 2))
        assertEquals(CirqaSyncListingWorkflow.Decision.TransactionLimitReached(false),
            workflow.next(null, 9, 0, 0, 4, null))
    }

    @Test fun stopsWhenFileOrPageBudgetIsReached() {
        val workflow = CirqaSyncListingWorkflow()
        assertEquals(CirqaSyncListingWorkflow.Decision.DownloadBudgetExhausted,
            workflow.next(null, null, CirqaSyntheticDownloadLimits.MAX_FILES, 0, 0, null))
        assertEquals(CirqaSyncListingWorkflow.Decision.DownloadBudgetExhausted,
            workflow.next(null, null, 0, CirqaSyntheticDownloadLimits.MAX_TOTAL_BYTES, 0, null))
        assertEquals(CirqaSyncListingWorkflow.Decision.PageLimitReached,
            workflow.next(null, null, 0, 0, CirqaSyncListingWorkflow.MAX_ITEM_LIST_PAGES, null))
    }

    @Test fun resetsTransactionFollowupBudget() {
        val workflow = CirqaSyncListingWorkflow()
        repeat(3) {
            workflow.next(null, 4, 0, 0, it, null)
            workflow.recordTransactionFollowupSent()
        }
        workflow.reset()
        assertEquals(CirqaSyncListingWorkflow.Decision.TransactionFollowup(4),
            workflow.next(null, 4, 0, 0, 1, null))
    }
}

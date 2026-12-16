package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaItemListContinuationPolicyTest {
    @Test fun sessionCursorHasPriorityAndDoesNotConsumeTransactionBudget() {
        val policy = CirqaItemListContinuationPolicy()

        assertEquals(
            CirqaItemListContinuationPolicy.Decision.SessionPage(9),
            policy.next(sessionId = 9, nextTransactionId = 42)
        )
        assertEquals(0, policy.transactionFollowups)
    }

    @Test fun populatedResponsesResetTheConsecutiveEmptyBudget() {
        val policy = CirqaItemListContinuationPolicy()
        repeat(3) { index ->
            assertEquals(
                CirqaItemListContinuationPolicy.Decision.TransactionFollowup(42L + index),
                policy.next(null, 42L + index)
            )
            assertTrue(policy.recordTransactionFollowupSent())
            policy.recordPageResponse(itemCount = 1, hasSessionCursor = false)
        }
        assertEquals(
            CirqaItemListContinuationPolicy.Decision.TransactionFollowup(99),
            policy.next(null, 99)
        )
        assertEquals(3, policy.transactionFollowups)
        assertEquals(0, policy.consecutiveEmptyResponses)
    }

    @Test fun stopsOnlyAfterThreeConsecutiveEmptyResponses() {
        val policy = CirqaItemListContinuationPolicy()
        repeat(4) { index ->
            assertEquals(CirqaItemListContinuationPolicy.Decision.TransactionFollowup(42), policy.next(null, 42))
            assertTrue(policy.recordTransactionFollowupSent())
            policy.recordPageResponse(itemCount = if (index == 0) 1 else 0, hasSessionCursor = false)
        }
        assertEquals(4, policy.transactionFollowups)
        assertEquals(3, policy.consecutiveEmptyResponses)
        assertEquals(
            CirqaItemListContinuationPolicy.Decision.TransactionLimitReached,
            policy.next(null, 42)
        )
        assertTrue(policy.stoppedAfterEmptyResponses)
    }

    @Test fun totalRequestBudgetStillBoundsAContinuousStreamOfItems() {
        val policy = CirqaItemListContinuationPolicy(maxTransactionFollowups = 2)
        repeat(2) {
            assertEquals(CirqaItemListContinuationPolicy.Decision.TransactionFollowup(42), policy.next(null, 42))
            assertTrue(policy.recordTransactionFollowupSent())
            policy.recordPageResponse(itemCount = 1, hasSessionCursor = false)
        }
        assertEquals(CirqaItemListContinuationPolicy.Decision.TransactionLimitReached, policy.next(null, 42))
        assertFalse(policy.stoppedAfterEmptyResponses)
    }

    @Test fun absentCursorAndTransactionMeansComplete() {
        val policy = CirqaItemListContinuationPolicy()

        assertEquals(
            CirqaItemListContinuationPolicy.Decision.Complete,
            policy.next(sessionId = null, nextTransactionId = null)
        )
    }

    @Test fun resetRestoresPerSyncFollowupBudget() {
        val policy = CirqaItemListContinuationPolicy(maxTransactionFollowups = 1)
        assertTrue(policy.recordTransactionFollowupSent())
        assertFalse(policy.recordTransactionFollowupSent())
        policy.recordPageResponse(itemCount = 0, hasSessionCursor = false)

        policy.reset()

        assertEquals(0, policy.transactionFollowups)
        assertEquals(0, policy.consecutiveEmptyResponses)
        assertTrue(policy.recordTransactionFollowupSent())
    }
}

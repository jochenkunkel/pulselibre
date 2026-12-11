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

    @Test fun transactionFollowupsAreBoundedAndThenStop() {
        val policy = CirqaItemListContinuationPolicy()
        val limit = CirqaItemListContinuationPolicy.CONNECT_OBSERVED_TRANSACTION_FOLLOWUPS

        repeat(limit) { index ->
            assertEquals(
                CirqaItemListContinuationPolicy.Decision.TransactionFollowup(42L + index),
                policy.next(null, 42L + index)
            )
            assertTrue(policy.recordTransactionFollowupSent())
        }

        assertEquals(
            CirqaItemListContinuationPolicy.Decision.TransactionLimitReached,
            policy.next(null, 99)
        )
        assertFalse(policy.recordTransactionFollowupSent())
        assertEquals(limit, policy.transactionFollowups)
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

        policy.reset()

        assertEquals(0, policy.transactionFollowups)
        assertTrue(policy.recordTransactionFollowupSent())
    }
}

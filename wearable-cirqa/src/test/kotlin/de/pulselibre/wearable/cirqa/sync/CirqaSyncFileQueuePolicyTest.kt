package de.pulselibre.wearable.cirqa.sync

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser
import de.pulselibre.wearable.cirqa.protocol.CirqaSyntheticDownloadLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaSyncFileQueuePolicyTest {
    private fun item(reference: Int, size: Long = 1) = CirqaFileAccessItemListParser.Item(
        uid = byteArrayOf(reference.toByte()), dataType = byteArrayOf(1), dataSize = size,
        flags = 0, referenceBytes = byteArrayOf(reference.toByte(), size.toByte())
    )

    @Test fun deduplicatesExactReferencesAcrossPushAndListSources() {
        val policy = CirqaSyncFileQueuePolicy()
        assertEquals(CirqaSyncFileQueuePolicy.Decision.Accepted, policy.admit(item(1)))
        assertEquals(CirqaSyncFileQueuePolicy.Decision.Duplicate, policy.admit(item(1)))
        assertEquals(CirqaSyncFileQueuePolicy.Decision.Accepted, policy.admit(item(1, size = 2)))
        assertEquals(2, policy.acceptedFiles)
    }

    @Test fun rejectsInvalidAndOverBudgetItemsWithoutCountingThem() {
        val policy = CirqaSyncFileQueuePolicy(maxFileBytes = 10)
        assertEquals(CirqaSyncFileQueuePolicy.Decision.InvalidSize, policy.admit(item(1, 0)))
        assertEquals(CirqaSyncFileQueuePolicy.Decision.InvalidSize, policy.admit(item(2, 11)))
        assertEquals(CirqaSyncFileQueuePolicy.Decision.Accepted, policy.admit(item(3, 10)))
        assertEquals(1, policy.acceptedFiles)
        assertEquals(10L, policy.acceptedBytes)
    }

    @Test fun rejectsFilesBeyondTheAggregateSessionBudget() {
        val policy = CirqaSyncFileQueuePolicy()
        val maxFile = CirqaSyntheticDownloadLimits.MAX_FILE_BYTES
        val filesWithinBudget = (CirqaSyntheticDownloadLimits.MAX_TOTAL_BYTES / maxFile).toInt()
        repeat(filesWithinBudget) { index ->
            assertEquals(CirqaSyncFileQueuePolicy.Decision.Accepted, policy.admit(item(index + 1, maxFile)))
        }
        assertEquals(CirqaSyncFileQueuePolicy.Decision.AggregateByteBudget, policy.admit(item(100, 1)))
        assertEquals(filesWithinBudget, policy.acceptedFiles)
        assertEquals(CirqaSyntheticDownloadLimits.MAX_TOTAL_BYTES, policy.acceptedBytes)
    }

    @Test fun clearsDeduplicationAndBudgetBetweenSessions() {
        val policy = CirqaSyncFileQueuePolicy()
        assertEquals(CirqaSyncFileQueuePolicy.Decision.Accepted, policy.admit(item(1)))
        policy.reset()
        assertEquals(CirqaSyncFileQueuePolicy.Decision.Accepted, policy.admit(item(1)))
        assertEquals(1, policy.acceptedFiles)
    }

    @Test fun plansPageInOrderAndStopsAtFirstBudgetRejection() {
        val policy = CirqaSyncFileQueuePolicy(maxFileBytes = 10)
        val actions = policy.admitPage(listOf(item(1), item(1), item(2, 11), item(3)))
        assertEquals(3, actions.size)
        assertTrue(actions[0] is CirqaSyncFileQueuePolicy.PageAction.Accepted)
        assertTrue(actions[1] is CirqaSyncFileQueuePolicy.PageAction.Duplicate)
        val rejected = actions[2] as CirqaSyncFileQueuePolicy.PageAction.Rejected
        assertEquals(CirqaSyncFileQueuePolicy.Decision.InvalidSize, rejected.reason)
        assertEquals(2, rejected.item.uid[0].toInt())
        assertEquals(1, policy.acceptedFiles)
    }

    @Test fun leavesVerifiedLocalImportsOutOfTheTransferBudget() {
        val policy = CirqaSyncFileQueuePolicy()
        val actions = policy.admitPage(listOf(item(1), item(2))) { it.uid[0].toInt() != 1 }
        assertTrue(actions[0] is CirqaSyncFileQueuePolicy.PageAction.VerifiedLocalImport)
        assertTrue(actions[1] is CirqaSyncFileQueuePolicy.PageAction.Accepted)
        assertEquals(1, policy.acceptedFiles)
    }

    @Test fun ownsFifoOrderAndClearsPendingItemsOnReset() {
        val policy = CirqaSyncFileQueuePolicy()
        policy.enqueueAccepted(item(1), 11)
        policy.enqueueAccepted(item(2), 12)
        assertEquals(2, policy.pendingCount)
        assertEquals(11L, policy.pollNext()?.localId)
        assertEquals(1, policy.pendingCount)
        policy.reset()
        assertEquals(0, policy.pendingCount)
        assertTrue(!policy.hasPending)
    }

    @Test fun nextPullUsesFifoOrderAndAllocatesIdsOnlyForValidFiles() {
        val policy = CirqaSyncFileQueuePolicy(maxFileBytes = 10)
        val ids = CirqaSyncRequestIdSequence(20)
        policy.enqueueAccepted(item(1, 11), 11)
        policy.enqueueAccepted(item(2, 10), 12)
        assertTrue(policy.nextPull(ids) is CirqaSyncFileQueuePolicy.PullDecision.InvalidSize)
        val ready = policy.nextPull(ids) as CirqaSyncFileQueuePolicy.PullDecision.Ready
        assertEquals(12L, ready.file.localId)
        assertEquals(20, ready.requestId)
        assertTrue(policy.nextPull(ids) is CirqaSyncFileQueuePolicy.PullDecision.Empty)
        assertEquals(21, ids.next())
    }
}

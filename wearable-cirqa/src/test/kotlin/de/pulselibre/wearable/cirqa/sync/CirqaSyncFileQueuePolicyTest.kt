package de.pulselibre.wearable.cirqa.sync

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser
import org.junit.Assert.assertEquals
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
        assertEquals(CirqaSyncFileQueuePolicy.Decision.AggregateByteBudget, policy.admit(item(4, 1)))
        assertEquals(1, policy.acceptedFiles)
        assertEquals(10L, policy.acceptedBytes)
    }

    @Test fun clearsDeduplicationAndBudgetBetweenSessions() {
        val policy = CirqaSyncFileQueuePolicy()
        assertEquals(CirqaSyncFileQueuePolicy.Decision.Accepted, policy.admit(item(1)))
        policy.reset()
        assertEquals(CirqaSyncFileQueuePolicy.Decision.Accepted, policy.admit(item(1)))
        assertEquals(1, policy.acceptedFiles)
    }
}

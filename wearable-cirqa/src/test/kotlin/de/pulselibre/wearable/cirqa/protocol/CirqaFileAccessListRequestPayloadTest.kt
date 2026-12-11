package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CirqaFileAccessListRequestPayloadTest {
    @Test fun initialRequestHasAnEmptyItemListRequestBody() {
        val request = requestFields(CirqaFileAccessListRequestPayload.smart())
        assertEquals(emptyList<Int>(), request.map { it.number })
    }

    @Test fun sessionAndTransactionUseDistinctCursorFields() {
        val session = requestFields(CirqaFileAccessListRequestPayload.smart(sessionId = 9))
        val transaction = requestFields(CirqaFileAccessListRequestPayload.smart(transactionId = 42))

        assertEquals(listOf(1), session.map { it.number })
        assertEquals(9L, session.single().varint)
        assertEquals(listOf(2), transaction.map { it.number })
        assertEquals(42L, transaction.single().varint)
    }

    @Test fun deltaFlagsAreOmittedForSessionPagesAndDuplicatedForTransactionContext() {
        val flag = byteArrayOf(1, 2, 3)
        val session = requestFields(CirqaFileAccessListRequestPayload.smart(sessionId = 9, excludeFlag = flag))
        val transaction = requestFields(
            CirqaFileAccessListRequestPayload.smart(transactionId = 42, excludeFlag = flag)
        )

        assertEquals(listOf(1), session.map { it.number })
        assertEquals(listOf(2, 4, 5), transaction.map { it.number })
    }

    @Test fun rejectsConflictingOrOutOfRangeCursors() {
        assertThrows(IllegalArgumentException::class.java) {
            CirqaFileAccessListRequestPayload.smart(sessionId = 1, transactionId = 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CirqaFileAccessListRequestPayload.smart(sessionId = 0x1_0000_0000L)
        }
    }

    private fun requestFields(smart: ByteArray): List<CirqaFileAccessItemListParser.Field> {
        val service = CirqaFileAccessItemListParser.fields(smart)!!.single { it.number == 43 }.bytes!!
        val request = CirqaFileAccessItemListParser.fields(service)!!.single { it.number == 9 }.bytes!!
        return CirqaFileAccessItemListParser.fields(request)!!
    }
}

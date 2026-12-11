package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class CirqaFileAccessPullRequestPayloadTest {
    @Test fun encodesDocumentedReferenceSubsetAndExplicitZeroFields() {
        val item = item()
        val request = pullFields(CirqaFileAccessPullRequestPayload.smart(item))
        val reference = CirqaFileAccessItemListParser.fields(request.single { it.number == 1 }.bytes!!)!!

        assertEquals(listOf(1, 2, 3), reference.map { it.number })
        assertEquals(listOf(1, 2, 3, 4), request.map { it.number })
        assertEquals(0L, request.single { it.number == 2 }.varint)
        assertEquals(0L, request.single { it.number == 3 }.varint)
        assertEquals(0L, request.single { it.number == 4 }.varint)
    }

    @Test fun compressionWindowIsOptional() {
        val item = item()

        assertEquals(
            listOf(1, 2, 3, 4),
            pullFields(CirqaFileAccessPullRequestPayload.smart(item)).map { it.number }
        )
        val withWindow = pullFields(CirqaFileAccessPullRequestPayload.smart(item, requestedCompressionWindow = 15))
        assertEquals(listOf(1, 2, 3, 4, 5), withWindow.map { it.number })
        assertEquals(15L, withWindow.last().varint)
    }

    private fun item() = CirqaFileAccessItemListParser.Item(
        uid = byteArrayOf(1, 2), dataType = byteArrayOf(8, 1), dataSize = 123, flags = 0
    )

    private fun pullFields(smart: ByteArray): List<CirqaFileAccessItemListParser.Field> {
        val service = CirqaFileAccessItemListParser.fields(smart)!!.single { it.number == 43 }.bytes!!
        val request = CirqaFileAccessItemListParser.fields(service)!!.single { it.number == 1 }.bytes!!
        return CirqaFileAccessItemListParser.fields(request)!!
    }
}

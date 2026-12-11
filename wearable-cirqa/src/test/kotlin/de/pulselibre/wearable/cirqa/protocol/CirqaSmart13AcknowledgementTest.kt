package de.pulselibre.wearable.cirqa.protocol


import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class CirqaSmart13AcknowledgementTest {
    @Test fun echoesEveryRequestedTypeWithAcceptedFlag() {
        val request = byteArrayOf(
            0x6a, 0x0c, 0x2a, 0x0a, 0x08, 0x01,
            0x12, 0x02, 0x08, 0x02,
            0x12, 0x02, 0x08, 0x07
        )

        val response = CirqaSmart13Acknowledgement.responseSmart(request) ?: error("Expected Smart 13 response")

        assertArrayEquals(
            byteArrayOf(
                0x6a, 0x10, 0x32, 0x0e, 0x08, 0x01,
                0x12, 0x04, 0x08, 0x02, 0x10, 0x01,
                0x12, 0x04, 0x08, 0x07, 0x10, 0x01
            ),
            response
        )
    }

    @Test fun wrapsReplyAs5044AndPreservesRequestId() {
        val request = byteArrayOf(0x6a, 0x08, 0x2a, 0x06, 0x08, 0x01, 0x12, 0x02, 0x08, 0x01)
        val response = CirqaSmart13Acknowledgement.responseSmart(request) ?: error("Expected Smart 13 response")

        val frame = CirqaSmart13Acknowledgement.gfdiFrame(0x1234, response)
        val header = GarminGfdiFrameValidator.inspectVerified(frame)
        val complete = GarminProtobufReassembler().acceptMessage(frame)

        assertNotNull(header)
        assertEquals(CirqaSmart13Acknowledgement.RESPONSE_TYPE, header?.messageType)
        assertNotNull(complete)
        assertEquals(0x1234, complete?.requestId)
        assertArrayEquals(response, complete?.payload ?: error("Expected complete 5044 response"))
    }

    @Test fun rejectsUnrelatedMalformedAndOversizedNotices() {
        assertNull(CirqaSmart13Acknowledgement.responseSmart(byteArrayOf(0x22, 0x00)))
        assertNull(CirqaSmart13Acknowledgement.responseSmart(byteArrayOf(0x6a, 0x02, 0x2a, 0x00)))

        val repeatedType = byteArrayOf(0x12, 0x02, 0x08, 0x01)
        val noticeBody = byteArrayOf(0x08, 0x01) + List(17) { repeatedType }.flatMap { it.toList() }.toByteArray()
        val service = byteArrayOf(0x2a, noticeBody.size.toByte()) + noticeBody
        val tooManyEntries = byteArrayOf(0x6a, service.size.toByte()) + service
        assertNull(CirqaSmart13Acknowledgement.responseSmart(tooManyEntries))
    }
}

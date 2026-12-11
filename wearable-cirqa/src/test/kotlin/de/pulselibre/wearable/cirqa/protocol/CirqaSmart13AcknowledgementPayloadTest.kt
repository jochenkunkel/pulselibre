package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

class CirqaSmart13AcknowledgementPayloadTest {
    @Test
    fun echoesEveryRequestedTypeWithAcceptedFlag() {
        val request = byteArrayOf(
            0x6a, 0x0c, 0x2a, 0x0a, 0x08, 0x01,
            0x12, 0x02, 0x08, 0x02,
            0x12, 0x02, 0x08, 0x07
        )
        assertContentEquals(
            byteArrayOf(
                0x6a, 0x10, 0x32, 0x0e, 0x08, 0x01,
                0x12, 0x04, 0x08, 0x02, 0x10, 0x01,
                0x12, 0x04, 0x08, 0x07, 0x10, 0x01
            ),
            CirqaSmart13AcknowledgementPayload.responseSmart(request)
        )
    }

    @Test
    fun rejectsUnrelatedMalformedAndOversizedNotices() {
        assertNull(CirqaSmart13AcknowledgementPayload.responseSmart(byteArrayOf(0x22, 0x00)))
        assertNull(CirqaSmart13AcknowledgementPayload.responseSmart(byteArrayOf(0x6a, 0x02, 0x2a, 0x00)))

        val repeatedType = byteArrayOf(0x12, 0x02, 0x08, 0x01)
        val noticeBody = byteArrayOf(0x08, 0x01) + List(17) { repeatedType }.flatMap { it.toList() }.toByteArray()
        val service = byteArrayOf(0x2a, noticeBody.size.toByte()) + noticeBody
        val tooManyEntries = byteArrayOf(0x6a, service.size.toByte()) + service
        assertNull(CirqaSmart13AcknowledgementPayload.responseSmart(tooManyEntries))
    }
}

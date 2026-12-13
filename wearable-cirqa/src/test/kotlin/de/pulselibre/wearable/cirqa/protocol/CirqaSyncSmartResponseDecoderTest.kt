package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CirqaSyncSmartResponseDecoderTest {
    @Test
    fun classifiesIndependentSyncMonitoringActivityAndFlagFacts() {
        val smart = bytesField(13, bytesField(2, byteArrayOf())) +
            bytesField(47, bytesField(4, bytesField(1, byteArrayOf()))) +
            bytesField(30, bytesField(2, byteArrayOf())) +
            bytesField(43, bytesField(16, bytesField(1, byteArrayOf(3))))

        val events = CirqaSyncSmartResponseDecoder.decode(smart)
        assertEquals(
            listOf(
                CirqaSyncSmartResponseDecoder.Event.SyncResponse,
                CirqaSyncSmartResponseDecoder.Event.MonitoringFlushResponse,
                CirqaSyncSmartResponseDecoder.Event.ActivitySubscribed,
                CirqaSyncSmartResponseDecoder.Event.SetFlagsResult(3)
            ),
            events
        )
    }

    @Test
    fun malformedAndUnrelatedSmartPayloadsProduceNoEvents() {
        assertEquals(emptyList(), CirqaSyncSmartResponseDecoder.decode(byteArrayOf(0x0a)))
        assertEquals(emptyList(), CirqaSyncSmartResponseDecoder.decode(byteArrayOf(0x08, 0x01)))
    }

    @Test
    fun setFlagsProto3MissingResultDefaultsToSuccess() {
        val smart = bytesField(43, bytesField(16, byteArrayOf()))
        val event = CirqaSyncSmartResponseDecoder.decode(smart).single()
        assertEquals(0L, assertIs<CirqaSyncSmartResponseDecoder.Event.SetFlagsResult>(event).result)
    }

    private fun bytesField(number: Int, bytes: ByteArray): ByteArray =
        varint((number shl 3) or 2) + varint(bytes.size) + bytes

    private fun varint(value: Int): ByteArray = when {
        value < 128 -> byteArrayOf(value.toByte())
        else -> byteArrayOf(((value and 127) or 128).toByte(), (value ushr 7).toByte())
    }
}

package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaLiveActivityChannelTest {
    @Test fun subscribeUsesTheConnectBytesOnTheRecorderHandle() {
        val ch = CirqaLiveActivityChannel(handle = 7)
        val req = ch.subscribeRequest()
        assertEquals(7, req[0].toInt())
        assertTrue(ch.subscribeSent)
        assertEquals(CirqaActivityStatus.mlValue(7, CirqaLiveActivityChannel.REQUEST_ID).toList(), req.toList())
    }

    @Test fun unrelatedBytesProduceNothing() {
        val r = CirqaLiveActivityChannel(3).accept(byteArrayOf(1, 2, 3, 4))
        assertTrue(r.writes.isEmpty()); assertEquals(null, r.stateCode); assertEquals(false, r.subscribed)
    }

    @Test fun deviceCoreServiceNoticeGetsTransportAndConnectCompatibleAcknowledgements() {
        val smart = byteArrayOf(0x6a, 0x08, 0x2a, 0x06, 0x08, 0x01, 0x12, 0x02, 0x08, 0x01)
        val frame = CirqaFileAccessListRequest.gfdiFrame(9, smart)
        val notification = byteArrayOf(7) + GarminMlCobsCodec.encodeDelimited(frame)

        val result = CirqaLiveActivityChannel(7).accept(notification)

        assertEquals(2, result.writes.size)
        assertEquals(7, result.writes[0][0].toInt())
        assertEquals(7, result.writes[1][0].toInt())
    }
}

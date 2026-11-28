package de.pulselibre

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
}

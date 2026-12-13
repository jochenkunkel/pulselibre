package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class CirqaSyncRequestTest {
    @Test
    fun buildsConnectShapedSyncRequest() {
        assertContentEquals(byteArrayOf(0x6a, 0x02, 0x0a, 0x00), CirqaSyncRequest.smart())
        val frame = CirqaSyncRequest.gfdiFrame(7)
        assertNotNull(GarminGfdiFrameValidator.inspectVerified(frame))
        assertEquals(CirqaSyncRequest.MESSAGE_TYPE, GarminGfdiMessageHeader.inspect(frame)?.type)
        val body = frame.copyOfRange(4, frame.size - 2)
        assertContentEquals(CirqaSyncRequest.smart(), body.copyOfRange(14, body.size))
    }

    @Test
    fun rejectsRequestIdsOutsideGfdiRange() {
        assertFailsWith<IllegalArgumentException> { CirqaSyncRequest.gfdiFrame(-1) }
        assertFailsWith<IllegalArgumentException> { CirqaSyncRequest.gfdiFrame(0x1_0000) }
    }
}

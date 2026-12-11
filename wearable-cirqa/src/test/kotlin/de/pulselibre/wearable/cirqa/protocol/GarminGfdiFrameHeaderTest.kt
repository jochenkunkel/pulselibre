package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GarminGfdiFrameHeaderTest {
    @Test
    fun identifiesKnownTypeAndRejectsShortOrLengthMismatch() {
        val packet = byteArrayOf(6, 0, 0xB3.toByte(), 0x13, 0, 0)
        val header = GarminGfdiFrameHeader.inspect(packet)
        assertEquals(6, header?.declaredLength)
        assertEquals(5043, header?.messageType)
        assertEquals("PROTOBUF_REQUEST", header?.knownType)
        assertNull(GarminGfdiFrameHeader.inspect(byteArrayOf(5, 0, 0, 0)))
        assertNull(GarminGfdiFrameHeader.inspect(byteArrayOf(7, 0, 0, 0, 0, 0)))
    }

    @Test
    fun unknownTypesStayUninterpreted() {
        assertEquals("UNKNOWN", GarminGfdiFrameHeader.inspect(byteArrayOf(6, 0, 1, 0, 0, 0))?.knownType)
    }
}

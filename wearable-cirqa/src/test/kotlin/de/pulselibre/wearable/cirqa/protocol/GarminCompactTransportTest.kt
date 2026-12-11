package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class GarminCompactTransportTest {
    @Test
    fun compactFrameHasValidEnvelopeAndCrc() {
        val payload = byteArrayOf(0xda.toByte(), 2, 2, 0x4a, 0)
        val frame = GarminCompactTransport.frame(0x39, 10, 1, payload)
        assertEquals(13, frame.size)
        assertEquals(0x39, frame[2].toInt() and 255)
        assertEquals(0x8a, frame[3].toInt() and 255)
        assertNotNull(GarminGfdiFrameValidator.inspectVerified(frame))
    }

    @Test
    fun sequenceAndCounterWrapIndependently() {
        val ids = GarminCompactTransport.Ids(127, 65535)
        assertEquals(127 to 65535, ids.next())
        assertEquals(1 to 0, ids.next())
        assertEquals(2 to 1, ids.next())
    }

    @Test
    fun rejectsInvalidIdentifiersAndOversizedProtobuf() {
        assertFailsWith<IllegalArgumentException> { GarminCompactTransport.frame(0x39, 0, 1, byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { GarminCompactTransport.frame(0x39, 128, 1, byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { GarminCompactTransport.frame(256, 1, 0, byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> {
            GarminCompactTransport.frame(0x39, 1, 0, ByteArray(65535 - GarminCompactTransport.FRAME_OVERHEAD_BYTES + 1))
        }
    }

    @Test
    fun preservesCompactFixtureBytes() {
        val payload = byteArrayOf(0xda.toByte(), 2, 2, 0x4a, 0)
        val frame = GarminCompactTransport.frame(0x39, 10, 1, payload)
        assertContentEquals(payload, frame.copyOfRange(6, frame.size - 2))
        assertEquals(1, frame[4].toInt() and 255)
        assertEquals(0, frame[5].toInt() and 255)
    }
}

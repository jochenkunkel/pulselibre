package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class GarminGfdiFrameEncoderTest {
    @Test
    fun encodesLengthTypeBodyAndLittleEndianCrc() {
        val frame = GarminGfdiFrameEncoder.encode(5043, byteArrayOf(1, 0, 0xff.toByte()))
        assertContentEquals(byteArrayOf(9, 0, 0xb3.toByte(), 0x13, 1, 0, 0xff.toByte()), frame.copyOfRange(0, 7))
        val crc = GarminCrc16Arc.compute(frame, 0, frame.size - 2)
        assertEquals(crc and 255, frame[frame.lastIndex - 1].toInt() and 255)
        assertEquals(crc ushr 8, frame.last().toInt() and 255)
        assertNotNull(GarminGfdiFrameValidator.inspectVerified(frame))
    }

    @Test
    fun acceptsEmptyBody() {
        val frame = GarminGfdiFrameEncoder.encode(5031, byteArrayOf())
        assertEquals(6, frame.size)
        assertNotNull(GarminGfdiFrameValidator.inspectVerified(frame))
    }

    @Test
    fun rejectsOutOfRangeMessageTypeAndOversizedBody() {
        assertFailsWith<IllegalArgumentException> { GarminGfdiFrameEncoder.encode(-1, byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { GarminGfdiFrameEncoder.encode(0x10000, byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> {
            GarminGfdiFrameEncoder.encode(5000, ByteArray(GarminGfdiFrameEncoder.MAX_BODY_BYTES + 1))
        }
    }
}

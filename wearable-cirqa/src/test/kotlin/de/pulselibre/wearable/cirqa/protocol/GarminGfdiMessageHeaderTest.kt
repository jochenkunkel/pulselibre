package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GarminGfdiMessageHeaderTest {
    private fun frame(typeLow: Int, typeHigh: Int, body: ByteArray): ByteArray {
        val size = body.size + 6
        val prefix = byteArrayOf(size.toByte(), (size ushr 8).toByte(), typeLow.toByte(), typeHigh.toByte()) + body
        val crc = GarminCrc16Arc.compute(prefix)
        return prefix + byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    @Test
    fun identifiesStandardHeaderAndAckFields() {
        val parsed = GarminGfdiMessageHeader.inspect(frame(0x88, 0x13, byteArrayOf(0x34, 0x12, 0)))
        assertEquals(5000, parsed?.type)
        assertFalse(parsed!!.compact)
        assertEquals(0x1234, parsed.responseTo)
        assertEquals(0, parsed.responseStatus)
        assertNull(parsed.sequence)
    }

    @Test
    fun compactHeaderPreservesAllSevenSequenceBits() {
        val parsed = GarminGfdiMessageHeader.inspect(frame(0x39, 0xff, byteArrayOf(0, 0)))
        assertEquals(5057, parsed?.type)
        assertTrue(parsed!!.compact)
        assertEquals(127, parsed.sequence)
    }

    @Test
    fun rejectsCorruptedCrc() {
        val packet = frame(0xB3, 0x13, byteArrayOf(1, 2))
        packet[packet.lastIndex] = (packet.last().toInt() xor 1).toByte()
        assertNull(GarminGfdiMessageHeader.inspect(packet))
    }
}

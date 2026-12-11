package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GarminGfdiFrameValidatorTest {
    private fun frame(type: Int = 5043): ByteArray {
        val prefix = byteArrayOf(7, 0, type.toByte(), (type ushr 8).toByte(), 0x55)
        val crc = GarminCrc16Arc.compute(prefix)
        return prefix + byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    @Test
    fun acceptsFrameOnlyWhenLengthAndCrcAreValid() {
        val packet = frame()
        assertEquals(5043, GarminGfdiFrameValidator.inspectVerified(packet)?.messageType)
        packet[2] = 0
        assertNull(GarminGfdiFrameValidator.inspectVerified(packet))
        val wrongLength = frame().also { it[0] = 8 }
        assertNull(GarminGfdiFrameValidator.inspectVerified(wrongLength))
        assertNull(GarminGfdiFrameValidator.inspectVerified(byteArrayOf(0, 0, 0)))
    }
}

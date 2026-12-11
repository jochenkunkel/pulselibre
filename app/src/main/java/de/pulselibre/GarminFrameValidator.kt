package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminCrc16Arc

/**
 * Pure offline integrity check for a complete GFDI frame.
 * Uses the standard reflected CRC-16/ARC parameters (poly 0xA001, init 0).
 * Does not parse FIT data, touch Bluetooth, or establish device identity.
 */
object GarminFrameValidator {
    fun crc16Arc(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int =
        GarminCrc16Arc.compute(bytes, offset, length)

    /** Null means incomplete, length mismatch, or CRC failure. */
    fun inspectVerified(packet: ByteArray): GarminFrameHeader.Header? {
        val header = GarminFrameHeader.inspect(packet) ?: return null
        val crcOffset = packet.size - 2
        val expected = (packet[crcOffset].toInt() and 0xff) or
            ((packet[crcOffset + 1].toInt() and 0xff) shl 8)
        return header.takeIf { crc16Arc(packet, 0, crcOffset) == expected }
    }
}

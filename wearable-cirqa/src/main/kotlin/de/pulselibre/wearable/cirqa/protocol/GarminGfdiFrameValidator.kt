package de.pulselibre.wearable.cirqa.protocol

/** Validates a complete GFDI frame's declared length, header and trailing CRC-16/ARC. */
object GarminGfdiFrameValidator {
    fun inspectVerified(packet: ByteArray): GarminGfdiFrameHeader.Header? {
        val header = GarminGfdiFrameHeader.inspect(packet) ?: return null
        val crcOffset = packet.size - 2
        val expected = (packet[crcOffset].toInt() and 0xff) or
            ((packet[crcOffset + 1].toInt() and 0xff) shl 8)
        return header.takeIf { GarminCrc16Arc.compute(packet, 0, crcOffset) == expected }
    }
}

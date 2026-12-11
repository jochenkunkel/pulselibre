package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminCrc16Arc
import de.pulselibre.wearable.cirqa.protocol.GarminGfdiFrameValidator

/**
 * Pure offline integrity check for a complete GFDI frame.
 * Uses the standard reflected CRC-16/ARC parameters (poly 0xA001, init 0).
 * Does not parse FIT data, touch Bluetooth, or establish device identity.
 */
object GarminFrameValidator {
    fun crc16Arc(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int =
        GarminCrc16Arc.compute(bytes, offset, length)

    /** Null means incomplete, length mismatch, or CRC failure. */
    fun inspectVerified(packet: ByteArray): GarminFrameHeader.Header? =
        GarminGfdiFrameValidator.inspectVerified(packet)?.let {
            GarminFrameHeader.Header(it.declaredLength, it.messageType, it.knownType)
        }
}

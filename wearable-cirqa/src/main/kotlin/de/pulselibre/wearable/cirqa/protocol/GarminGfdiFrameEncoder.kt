package de.pulselibre.wearable.cirqa.protocol

/** Encodes a standard little-endian GFDI frame with its trailing CRC-16/ARC. */
object GarminGfdiFrameEncoder {
    fun encode(messageType: Int, body: ByteArray): ByteArray {
        require(messageType in 0..0xffff)
        require(body.size <= MAX_BODY_BYTES)
        val length = body.size + FRAME_OVERHEAD_BYTES
        val prefix = byteArrayOf(
            length.toByte(), (length ushr 8).toByte(),
            messageType.toByte(), (messageType ushr 8).toByte()
        ) + body
        val crc = GarminCrc16Arc.compute(prefix)
        return prefix + byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    const val FRAME_OVERHEAD_BYTES = 6
    const val MAX_BODY_BYTES = 0xffff - FRAME_OVERHEAD_BYTES
}

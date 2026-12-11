package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec
import de.pulselibre.wearable.cirqa.protocol.GarminGfdiFrameEncoder

/**
 * Offline-only candidate for the legacy GFDI 5007 PENDING_UPLOADS_ONLY request.
 * Construction performs no Bluetooth I/O; any device test is separately gated.
 */
object CirqaLegacy5007RequestCandidate {
    const val MESSAGE_TYPE = 5007
    const val PENDING_UPLOADS_ONLY = 0x03
    const val MAX_GATT_VALUE_BYTES_AT_DEFAULT_MTU = 20

    fun body(): ByteArray = byteArrayOf(PENDING_UPLOADS_ONLY.toByte())

    /** GFDI envelope candidate: u16LE length | u16LE type | body | CRC-16/ARC LE. */
    fun gfdiFrame(): ByteArray {
        val payload = body()
        return GarminGfdiFrameEncoder.encode(MESSAGE_TYPE, payload)
    }

    /** Existing ML COBS framing, including zero delimiters. */
    fun cobsDelimitedFrame(): ByteArray {
        val frame = gfdiFrame()
        return GarminMlCobsCodec.encodeDelimited(frame)
    }

    /**
     * Characteristic value for a runtime-assigned GFDI handle; not an ATT PDU.
     */
    fun mlGattValueCandidate(dynamicHandle: Int): ByteArray {
        require(dynamicHandle in 1..127)
        return byteArrayOf(dynamicHandle.toByte()) + cobsDelimitedFrame()
    }

    /** The response payload uses its first byte as status. */
    fun connectResponseStatus(responsePayload: ByteArray): Int? =
        responsePayload.firstOrNull()?.toInt()?.and(0xff)

    fun isConnectResponseSupported(responsePayload: ByteArray): Boolean =
        connectResponseStatus(responsePayload) == 0
}

package de.pulselibre.wearable.cirqa.protocol

/**
 * Pure Smart and GFDI encoding for one Connect-shaped FileAccess sync_request.
 * Encoding does not transmit; callers must retain their explicit send gate because
 * a sync request can cause the band to begin uploading buffered files.
 */
object CirqaSyncRequest {
    const val MESSAGE_TYPE = 5043

    /** Smart{ field13 = CoreService{ field1 = empty SyncRequest } }. */
    fun smart(): ByteArray = byteArrayOf(0x6a, 0x02, 0x0a, 0x00)

    /** Build the GFDI payload. BLE handle prefix and ML COBS framing belong to the transport caller. */
    fun gfdiFrame(requestId: Int): ByteArray {
        require(requestId in 0..0xffff)
        val smart = smart()
        val body = byteArrayOf(
            requestId.toByte(), (requestId ushr 8).toByte(),
            0, 0, 0, 0,
            smart.size.toByte(), (smart.size ushr 8).toByte(),
            (smart.size ushr 16).toByte(), (smart.size ushr 24).toByte(),
            smart.size.toByte(), (smart.size ushr 8).toByte(),
            (smart.size ushr 16).toByte(), (smart.size ushr 24).toByte()
        ) + smart
        return GarminGfdiFrameEncoder.encode(MESSAGE_TYPE, body)
    }
}

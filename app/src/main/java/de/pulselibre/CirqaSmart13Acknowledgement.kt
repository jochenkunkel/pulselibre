package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaSmart13AcknowledgementPayload

/** Connect-compatible reply to CoreService's device-initiated Smart 13 field 5 notice. */
object CirqaSmart13Acknowledgement {
    const val REQUEST_TYPE = 5043
    const val RESPONSE_TYPE = 5044
    /** Returns Smart{13:{6:{1:1,2:{1:type,2:1}...}}}, or null for unrelated/malformed messages. */
    fun responseSmart(requestSmart: ByteArray): ByteArray? = CirqaSmart13AcknowledgementPayload.responseSmart(requestSmart)

    fun gfdiFrame(requestId: Int, responseSmart: ByteArray): ByteArray {
        require(requestId in 0..0xffff)
        require(responseSmart.isNotEmpty())
        val sizeBytes = littleEndian32(responseSmart.size)
        val body = byteArrayOf(requestId.toByte(), (requestId ushr 8).toByte()) +
            byteArrayOf(0, 0, 0, 0) + sizeBytes + sizeBytes + responseSmart
        val size = body.size + 6
        val prefix = byteArrayOf(size.toByte(), (size ushr 8).toByte(),
            RESPONSE_TYPE.toByte(), (RESPONSE_TYPE ushr 8).toByte()) + body
        val crc = GarminFrameValidator.crc16Arc(prefix)
        return prefix + byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    fun mlValue(handle: Int, requestId: Int, requestSmart: ByteArray): ByteArray? {
        require(handle in 1..127)
        val response = responseSmart(requestSmart) ?: return null
        return byteArrayOf(handle.toByte()) + GarminFileListRequest.cobs(gfdiFrame(requestId, response))
    }

    private fun littleEndian32(value: Int): ByteArray = byteArrayOf(
        value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte()
    )
}

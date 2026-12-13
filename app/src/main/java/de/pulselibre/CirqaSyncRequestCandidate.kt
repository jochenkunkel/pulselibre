package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec

import de.pulselibre.wearable.cirqa.protocol.GarminGfdiFrameEncoder

/**
 * OFFLINE candidate — not sent automatically, requires explicit approval.
 *
 * Candidate payload: `Smart{ core_service{ sync_request{ use_this_connection=false } } }`
 * through the GFDI protobuf messenger (5043). File transfer is gated on
 * `sync_response`; proto3 omits the default-false bool, so the nested request
 * message is empty on the wire.
 *
 * CAUTION: a sync request may make the device start uploading buffered data and
 * may trigger device-side disposition (e.g. archiving after a successful
 * upload). We never send archive/flag commands ourselves. Explicit release
 * required before any transmission.
 */
object CirqaSyncRequestCandidate {
    const val MESSAGE_TYPE = 5043

    /** Smart{ field13 = CoreService{ field1 = empty SyncRequest } } */
    fun smart(): ByteArray = byteArrayOf(0x6a, 0x02, 0x0a, 0x00)

    fun gfdiFrame(requestId: Int): ByteArray {
        require(requestId in 0..0xffff)
        val smart = smart()
        val body = byteArrayOf(
            requestId.toByte(), (requestId ushr 8).toByte(),
            0, 0, 0, 0,
            smart.size.toByte(), (smart.size ushr 8).toByte(), (smart.size ushr 16).toByte(), (smart.size ushr 24).toByte(),
            smart.size.toByte(), (smart.size ushr 8).toByte(), (smart.size ushr 16).toByte(), (smart.size ushr 24).toByte()
        ) + smart
        return GarminGfdiFrameEncoder.encode(MESSAGE_TYPE, body)
    }

    fun mlValue(handle: Int, requestId: Int): ByteArray {
        require(handle in 1..127)
        return byteArrayOf(handle.toByte()) + GarminMlCobsCodec.encodeDelimited(gfdiFrame(requestId))
    }
}

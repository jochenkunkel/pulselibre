package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaSyncRequest
import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec

/**
 * Transport adapter for the explicitly gated sync_request candidate. Transmission can start buffered uploads,
 * so this adapter must only be called from the existing explicit user-approved sync path.
 */
object CirqaSyncRequestCandidate {
    /** Prefix the protocol-owned request with its negotiated ML handle and COBS framing. */
    fun mlValue(handle: Int, requestId: Int): ByteArray {
        require(handle in 1..127)
        return byteArrayOf(handle.toByte()) + GarminMlCobsCodec.encodeDelimited(
            CirqaSyncRequest.gfdiFrame(requestId)
        )
    }
}

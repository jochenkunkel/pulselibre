package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminGfdiFrameEncoder

/**
 * Offline-only HANDSHAKE_COMPLETE candidate.
 * No host identity, capability change, Bluetooth I/O or automatic activation.
 */
object CirqaLegacy5030RequestCandidate {
    fun gfdiFrame(): ByteArray {
        val body = CirqaConnect531SystemEvent.body(CirqaConnect531SystemEvent.HANDSHAKE_COMPLETE)
        return GarminGfdiFrameEncoder.encode(CirqaConnect531SystemEvent.TYPE, body)
    }
}

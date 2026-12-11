package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminCobsStreamFramer

/**
 * Offline-only incremental COBS framer for a continuous GFDI byte stream such
 * as Classic RFCOMM. BLE notifications carry one delimited frame each, but a
 * socket delivers an arbitrary byte stream; frames may be split or coalesced.
 *
 * No transport, no Bluetooth, no device writes.
 */
class CirqaRfcommStreamFramer(private val maxFrameBytes: Int = CirqaRfcommSpec.MAX_FRAME_BYTES) {
    private val delegate = GarminCobsStreamFramer(maxFrameBytes)

    val rejected: Int get() = delegate.rejected
    val framesDecoded: Int get() = delegate.framesDecoded

    /** Feed an arbitrary socket chunk; return every complete decoded COBS frame. */
    fun accept(bytes: ByteArray): List<ByteArray> = delegate.accept(bytes)

    fun reset() = delegate.reset()
}

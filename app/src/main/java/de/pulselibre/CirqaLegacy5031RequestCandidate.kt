package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec

import de.pulselibre.wearable.cirqa.protocol.GarminGfdiFrameEncoder

/** Offline-only request candidate with an empty 5031 body. */
object CirqaLegacy5031RequestCandidate {
    const val MESSAGE_TYPE = 5031

    fun body(): ByteArray = byteArrayOf()

    fun gfdiFrame(): ByteArray {
        return GarminGfdiFrameEncoder.encode(MESSAGE_TYPE, body())
    }

    fun mlGattValueCandidate(dynamicHandle: Int): ByteArray {
        require(dynamicHandle in 1..127)
        return byteArrayOf(dynamicHandle.toByte()) + GarminMlCobsCodec.encodeDelimited(gfdiFrame())
    }
}

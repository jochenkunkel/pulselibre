package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec

import de.pulselibre.wearable.cirqa.protocol.CirqaLegacy5002Codec

import de.pulselibre.wearable.cirqa.protocol.GarminGfdiFrameEncoder

/** Legacy directory/file read request candidate. */
object CirqaLegacy5002RequestCandidate {
    const val MESSAGE_TYPE = 5002

    fun gfdiFrame(fileIndex: Int, compressed: Boolean = false): ByteArray {
        val body = CirqaLegacy5002Codec.request(fileIndex, compressed)
        return GarminGfdiFrameEncoder.encode(MESSAGE_TYPE, body)
    }

    fun mlGattValueCandidate(dynamicHandle: Int, fileIndex: Int, compressed: Boolean = false): ByteArray {
        require(dynamicHandle in 1..127)
        return byteArrayOf(dynamicHandle.toByte()) + GarminMlCobsCodec.encodeDelimited(
            gfdiFrame(fileIndex, compressed)
        )
    }
}

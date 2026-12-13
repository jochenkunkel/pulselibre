package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec

import de.pulselibre.wearable.cirqa.protocol.GarminGfdiFrameEncoder

/** Positive, read-only acknowledgement for one fully validated uncompressed 5004 chunk. */
object CirqaLegacy5004AckCandidate {
    const val MESSAGE_TYPE = 5000
    const val RESPONSE_TO = 5004

    fun gfdiFrame(nextOffset: Int): ByteArray {
        require(nextOffset >= 0)
        val body = byteArrayOf(
            RESPONSE_TO.toByte(), (RESPONSE_TO ushr 8).toByte(),
            0, // GFDI status = ACK
            0, // transfer status = OK
            nextOffset.toByte(), (nextOffset ushr 8).toByte(),
            (nextOffset ushr 16).toByte(), (nextOffset ushr 24).toByte()
        )
        return GarminGfdiFrameEncoder.encode(MESSAGE_TYPE, body)
    }

    fun mlGattValueCandidate(dynamicHandle: Int, nextOffset: Int): ByteArray {
        require(dynamicHandle in 1..127)
        return byteArrayOf(dynamicHandle.toByte()) +
            GarminMlCobsCodec.encodeDelimited(gfdiFrame(nextOffset))
    }
}

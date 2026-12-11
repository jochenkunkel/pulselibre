package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.Cirqa5050BodyParser as ProtocolCirqa5050BodyParser

/** App-facing adapter for the offline 5050 response-body parser. */
object Cirqa5050BodyParser {
    data class Parsed(val declaredBitmapBytes: Int, val bitmap: ByteArray, val tailBytes: Int)

    fun parse(body: ByteArray): Parsed? = ProtocolCirqa5050BodyParser.parse(body)?.let {
        Parsed(it.declaredBitmapBytes, it.bitmap, it.tailBytes)
    }
}

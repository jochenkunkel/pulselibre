package de.pulselibre.wearable.cirqa.protocol

/** Offline parser for the bounded 5050 length-prefixed body. Does not assign capability semantics. */
object Cirqa5050BodyParser {
    data class Parsed(val declaredBitmapBytes: Int, val bitmap: ByteArray, val tailBytes: Int)

    fun parse(body: ByteArray): Parsed? {
        if (body.isEmpty()) return null
        val count = body[0].toInt() and 255
        if (body.size - 1 < count) return null
        return Parsed(count, body.copyOfRange(1, count + 1), body.size - count - 1)
    }
}

package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminGfdiFrameHeader

/** App-facing adapter for pure GFDI header inspection; does not validate CRC or parse the body. */
object GarminFrameHeader {
    data class Header(val declaredLength: Int, val messageType: Int, val knownType: String)

    fun inspect(packet: ByteArray): Header? = GarminGfdiFrameHeader.inspect(packet)?.let {
        Header(it.declaredLength, it.messageType, it.knownType)
    }
}

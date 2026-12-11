package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminGfdiMessageHeader

/**
 * Structural GFDI header interpretation based on the public Gadgetbridge Garmin
 * protocol documentation. Never constructs or transmits acknowledgements.
 */
object GarminGfdiHeader {
    data class Header(
        val type: Int,
        val sequence: Int?,
        val compact: Boolean,
        val responseTo: Int?,
        val responseStatus: Int?
    )

    fun inspect(frame: ByteArray): Header? = GarminGfdiMessageHeader.inspect(frame)?.let {
        Header(it.type, it.sequence, it.compact, it.responseTo, it.responseStatus)
    }

    fun describe(frame: ByteArray): String {
        val h = inspect(frame) ?: return "GFDI-Header=UNGÜLTIG"
        return "GFDI-Header: Typ=" + h.type +
            "; Format=" + (if (h.compact) "kompakt" else "16-bit") +
            "; Sequenz=" + (h.sequence?.toString() ?: "keine") +
            "; Antwort-auf=" + (h.responseTo?.toString() ?: "keine") +
            "; Status=" + (h.responseStatus?.toString() ?: "keiner")
    }
}

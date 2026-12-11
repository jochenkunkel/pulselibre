package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaSupportedFileTypesParser

/** App-facing adapter for the pure GFDI 5031 Supported File Types parser. */
object CirqaLegacyFileTypesParser {
    data class FileType(val type: Int, val subtype: Int, val name: String)

    fun parse(body: ByteArray): List<FileType>? =
        CirqaSupportedFileTypesParser.parse(body)?.map { FileType(it.type, it.subtype, it.name) }
}

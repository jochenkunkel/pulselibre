package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaLegacyDirectoryParser as ProtocolDirectoryParser

/** App-facing adapter for the structurally parsed candidate legacy directory body. */
object CirqaLegacyDirectoryParser {
    data class Entry(
        val fileIndex: Int,
        val type: Int,
        val subtypeBytes: List<Int>,
        val reserved: Int,
        val attributes: Int,
        val fieldA: Long,
        val fieldB: Long
    ) {
        val size: Long get() = fieldA
        val timestamp: Long get() = fieldB
        val subtype: Int get() = subtypeBytes[0]
        val readable: Boolean get() = attributes and 0x80 != 0
    }

    data class Directory(val header: ByteArray, val entries: List<Entry>)

    fun parse(bytes: ByteArray): Directory? =
        ProtocolDirectoryParser.parse(bytes, CirqaLegacyDownloadLimits.MAX_DIRECTORY_BYTES)?.toAppModel()

    fun parseForDownload(bytes: ByteArray): Directory? =
        ProtocolDirectoryParser.parseForDownload(bytes, CirqaLegacyDownloadLimits.MAX_DIRECTORY_BYTES)?.toAppModel()

    private fun ProtocolDirectoryParser.Directory.toAppModel() =
        Directory(header, entries.map { Entry(it.fileIndex, it.type, it.subtypeBytes, it.reserved, it.attributes, it.fieldA, it.fieldB) })
}

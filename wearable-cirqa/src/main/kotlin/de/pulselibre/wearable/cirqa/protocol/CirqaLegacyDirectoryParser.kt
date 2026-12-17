package de.pulselibre.wearable.cirqa.protocol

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
        parseProtocol(bytes, CirqaLegacyDownloadLimits.MAX_DIRECTORY_BYTES)

    fun parseForDownload(bytes: ByteArray): Directory? =
        parseForDownloadProtocol(bytes, CirqaLegacyDownloadLimits.MAX_DIRECTORY_BYTES)

    /** Bound-parameterized entry points so tests can exercise size limits without huge fixtures. */
    internal fun parse(bytes: ByteArray, maxBytes: Int): Directory? = parseProtocol(bytes, maxBytes)

    internal fun parseForDownload(bytes: ByteArray, maxBytes: Int): Directory? =
        parseForDownloadProtocol(bytes, maxBytes)

    private fun parseProtocol(bytes: ByteArray, maxBytes: Int): Directory? {
        require(maxBytes >= 16)
        if (bytes.size !in 16..maxBytes || (bytes.size - 16) % 16 != 0) return null
        fun u8(i: Int) = bytes[i].toInt() and 255
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        fun u32(i: Int): Long = u8(i).toLong() or (u8(i + 1).toLong() shl 8) or
            (u8(i + 2).toLong() shl 16) or (u8(i + 3).toLong() shl 24)
        val entries = (16 until bytes.size step 16).map { i ->
            Entry(u16(i), u8(i + 2), listOf(u8(i + 3), u8(i + 4), u8(i + 5)), u8(i + 6),
                u8(i + 7), u32(i + 8), u32(i + 12))
        }
        return Directory(bytes.copyOfRange(0, 16), entries)
    }

    private fun parseForDownloadProtocol(bytes: ByteArray, maxBytes: Int): Directory? =
        parseProtocol(bytes, maxBytes)?.takeIf { it.entries.map(Entry::fileIndex).toSet().size == it.entries.size }
}

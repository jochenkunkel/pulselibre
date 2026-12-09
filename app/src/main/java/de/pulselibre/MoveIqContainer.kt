package de.pulselibre

/**
 * Band files labelled `format_0` start with the ASCII tag `MOVEIQ`, a short preamble and then one complete FIT file
 * (S25 09.12.2026: 21 of 21 archived files, FIT at byte 38, header and file CRC valid, file_id.type 4). Because the FIT
 * does not start at byte 0, the sync stored them as non-FIT: never imported, never marked, pulled again on every sync.
 *
 * This only locates the embedded FIT envelope. The caller must still pass it through [FitFileHeader.inspectVerified]
 * (header and CRC) before anything is stored or imported; the original container stays archived unchanged. Bytes after
 * the FIT are not interpreted.
 */
internal object MoveIqContainer {
    private val TAG = "MOVEIQ".toByteArray(Charsets.US_ASCII)

    /** The FIT signature must start within this many bytes, so a stray ".FIT" deep in the payload is never used. */
    const val MAX_PREAMBLE_BYTES = 256

    fun isContainer(data: ByteArray): Boolean =
        data.size >= TAG.size && TAG.indices.all { data[it] == TAG[it] }

    /** The embedded FIT bytes (header..CRC), or null when [data] is no MOVEIQ container or the envelope is out of bounds. */
    fun embeddedFit(data: ByteArray): ByteArray? {
        if (!isContainer(data)) return null
        val lastSignature = minOf(MAX_PREAMBLE_BYTES, data.size - 4)
        for (signature in TAG.size + 8..lastSignature) {
            if (data[signature] != '.'.code.toByte() || data[signature + 1] != 'F'.code.toByte() ||
                data[signature + 2] != 'I'.code.toByte() || data[signature + 3] != 'T'.code.toByte()) continue
            val start = signature - 8
            val headerSize = data[start].toInt() and 0xff
            if (headerSize != 12 && headerSize != 14) return null
            val dataSize = (data[start + 4].toLong() and 0xff) or
                ((data[start + 5].toLong() and 0xff) shl 8) or
                ((data[start + 6].toLong() and 0xff) shl 16) or
                ((data[start + 7].toLong() and 0xff) shl 24)
            val end = start + headerSize + dataSize + 2L
            if (end > data.size || end - start > FitFileHeader.MAX_FILE_BYTES) return null
            return data.copyOfRange(start, end.toInt())
        }
        return null
    }
}

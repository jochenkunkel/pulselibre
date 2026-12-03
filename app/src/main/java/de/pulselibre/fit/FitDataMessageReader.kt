package de.pulselibre.fit

/** Resolves a FIT data header and the byte offsets of its defined fields. */
internal object FitDataMessageReader {
    data class ParsedDataMessage(
        val localType: Int,
        val definition: FitDefinitionMessageReader.Definition,
        val fieldOffsets: Map<FitDefinitionMessageReader.FieldDefinition, Int>,
        val developerFieldOffsets: Map<FitDefinitionMessageReader.DeveloperFieldDefinition, Int>,
        val nextCursor: Int
    )

    fun read(
        bytes: ByteArray,
        recordHeaderOffset: Int,
        dataEnd: Int,
        definitions: Array<FitDefinitionMessageReader.Definition?>
    ): ParsedDataMessage? {
        if (recordHeaderOffset < 0 || dataEnd > bytes.size || recordHeaderOffset >= dataEnd) return null
        val headerByte = u8(bytes, recordHeaderOffset)
        val compressed = headerByte and COMPRESSED_TIMESTAMP_MASK != 0
        if (!compressed && headerByte and RESERVED_DATA_HEADER_MASK != 0) return null

        val localType = if (compressed) (headerByte ushr LOCAL_TYPE_SHIFT) and COMPRESSED_LOCAL_TYPE_MASK
            else headerByte and LOCAL_TYPE_MASK
        val definition = definitions.getOrNull(localType) ?: return null
        var cursor = recordHeaderOffset + 1
        val fieldOffsets = LinkedHashMap<FitDefinitionMessageReader.FieldDefinition, Int>()
        for (field in definition.fields) {
            if (!requireBytes(cursor, field.size, dataEnd)) return null
            fieldOffsets[field] = cursor
            cursor += field.size
        }

        val developerFieldOffsets = LinkedHashMap<FitDefinitionMessageReader.DeveloperFieldDefinition, Int>()
        for (field in definition.developerFields) {
            if (!requireBytes(cursor, field.size, dataEnd)) return null
            developerFieldOffsets[field] = cursor
            cursor += field.size
        }

        return ParsedDataMessage(
            localType = localType,
            definition = definition,
            fieldOffsets = fieldOffsets,
            developerFieldOffsets = developerFieldOffsets,
            nextCursor = cursor
        )
    }

    private fun requireBytes(cursor: Int, count: Int, end: Int): Boolean =
        count >= 0 && cursor <= end - count

    private fun u8(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xff

    private const val COMPRESSED_TIMESTAMP_MASK = 0x80
    private const val RESERVED_DATA_HEADER_MASK = 0x30
    private const val LOCAL_TYPE_MASK = 0x0f
    private const val LOCAL_TYPE_SHIFT = 5
    private const val COMPRESSED_LOCAL_TYPE_MASK = 0x03
}

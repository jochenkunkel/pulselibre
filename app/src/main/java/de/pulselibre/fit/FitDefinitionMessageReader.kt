package de.pulselibre.fit

/** Parses one FIT definition message and its standard/developer field descriptors. */
internal object FitDefinitionMessageReader {
    data class FieldDefinition(val number: Int, val size: Int, val baseType: Int)
    data class DeveloperFieldDefinition(val number: Int, val size: Int, val index: Int)
    data class Definition(
        val globalNumber: Int,
        val bigEndian: Boolean,
        val fields: List<FieldDefinition>,
        val developerFields: List<DeveloperFieldDefinition>
    )
    data class ParsedDefinition(val localType: Int, val definition: Definition, val nextCursor: Int)

    fun read(bytes: ByteArray, recordHeaderOffset: Int, dataEnd: Int): ParsedDefinition? {
        if (recordHeaderOffset < 0 || dataEnd > bytes.size || recordHeaderOffset >= dataEnd) return null
        val headerByte = u8(bytes, recordHeaderOffset)
        val compressed = headerByte and COMPRESSED_TIMESTAMP_MASK != 0
        if (compressed || headerByte and DEFINITION_MESSAGE_MASK == 0 ||
            headerByte and RESERVED_HEADER_MASK != 0
        ) return null

        var cursor = recordHeaderOffset + 1
        if (!requireBytes(cursor, DEFINITION_FIXED_BYTES, dataEnd)) return null
        val reserved = u8(bytes, cursor++)
        val architecture = u8(bytes, cursor++)
        if (reserved != 0 || architecture !in LITTLE_ENDIAN_ARCHITECTURE..BIG_ENDIAN_ARCHITECTURE) return null
        val globalNumber = FitFieldValueReader.readU16(bytes, cursor, architecture == BIG_ENDIAN_ARCHITECTURE)
        cursor += U16_BYTES
        val fieldCount = u8(bytes, cursor++)
        if (!requireBytes(cursor, fieldCount * FIELD_DESCRIPTOR_BYTES, dataEnd)) return null
        val fields = ArrayList<FieldDefinition>(fieldCount)
        repeat(fieldCount) {
            val number = u8(bytes, cursor++)
            val size = u8(bytes, cursor++)
            val baseType = u8(bytes, cursor++)
            if (size == 0) return null
            fields += FieldDefinition(number, size, baseType)
        }

        val developerFields = mutableListOf<DeveloperFieldDefinition>()
        if (headerByte and DEVELOPER_FIELDS_MASK != 0) {
            if (!requireBytes(cursor, U8_BYTES, dataEnd)) return null
            val developerCount = u8(bytes, cursor++)
            if (!requireBytes(cursor, developerCount * FIELD_DESCRIPTOR_BYTES, dataEnd)) return null
            repeat(developerCount) {
                val number = u8(bytes, cursor++)
                val size = u8(bytes, cursor++)
                val index = u8(bytes, cursor++)
                if (size == 0) return null
                developerFields += DeveloperFieldDefinition(number, size, index)
            }
        }

        return ParsedDefinition(
            localType = headerByte and LOCAL_TYPE_MASK,
            definition = Definition(
                globalNumber = globalNumber,
                bigEndian = architecture == BIG_ENDIAN_ARCHITECTURE,
                fields = fields,
                developerFields = developerFields
            ),
            nextCursor = cursor
        )
    }

    private fun requireBytes(cursor: Int, count: Int, end: Int): Boolean =
        count >= 0 && cursor <= end - count

    private fun u8(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xff

    private const val COMPRESSED_TIMESTAMP_MASK = 0x80
    private const val DEFINITION_MESSAGE_MASK = 0x40
    private const val DEVELOPER_FIELDS_MASK = 0x20
    private const val RESERVED_HEADER_MASK = 0x10
    private const val LOCAL_TYPE_MASK = 0x0f
    private const val LITTLE_ENDIAN_ARCHITECTURE = 0
    private const val BIG_ENDIAN_ARCHITECTURE = 1
    private const val DEFINITION_FIXED_BYTES = 5
    private const val U8_BYTES = 1
    private const val U16_BYTES = 2
    private const val FIELD_DESCRIPTOR_BYTES = 3
}

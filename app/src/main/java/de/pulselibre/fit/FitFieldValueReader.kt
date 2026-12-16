package de.pulselibre.fit

/** Reads supported FIT scalar encodings without assigning profile meaning to them. */
internal object FitFieldValueReader {
    fun readSupportedUnsigned(
        bytes: ByteArray,
        offset: Int,
        baseTypeCode: Int,
        size: Int,
        bigEndian: Boolean,
        expectedBaseType: Int
    ): Long? {
        val base = baseTypeCode and BASE_TYPE_MASK
        if (base != expectedBaseType) return null
        val expectedSize = when (base) {
            UINT8 -> 1
            UINT16 -> 2
            UINT32 -> 4
            else -> return null
        }
        if (size != expectedSize) return null
        return when (expectedSize) {
            1 -> (bytes[offset].toInt() and 0xff).toLong()
            2 -> readU16(bytes, offset, bigEndian).toLong()
            else -> readU32(bytes, offset, bigEndian)
        }
    }

    fun readSupportedSigned16(bytes: ByteArray, offset: Int, baseTypeCode: Int, size: Int, bigEndian: Boolean): Int? {
        if (baseTypeCode and BASE_TYPE_MASK != SINT16 || size != 2) return null
        val raw = readU16(bytes, offset, bigEndian)
        return if (raw and 0x8000 != 0) raw - 0x1_0000 else raw
    }

    fun readCandidateValue(
        bytes: ByteArray,
        offset: Int,
        baseTypeCode: Int,
        size: Int,
        bigEndian: Boolean,
        expectedBaseType: Int
    ): Long? {
        val base = baseTypeCode and BASE_TYPE_MASK
        val expected = expectedBaseType and BASE_TYPE_MASK
        // Garmin writes the one-byte SpO₂ mode as uint8 although the profile declares enum.
        val oneByteCodes = setOf(ENUM, UINT8)
        if (base != expected && !(base in oneByteCodes && expected in oneByteCodes)) return null
        return when (base) {
            ENUM, UINT8, BYTE -> if (size == 1) (bytes[offset].toInt() and 0xff).toLong() else null
            SINT8 -> if (size == 1) bytes[offset].toLong() else null
            SINT16 -> if (size == 2) {
                val raw = readU16(bytes, offset, bigEndian)
                (if (raw and 0x8000 != 0) raw - 0x1_0000 else raw).toLong()
            } else null
            UINT16 -> if (size == 2) readU16(bytes, offset, bigEndian).toLong() else null
            UINT32 -> if (size == 4) readU32(bytes, offset, bigEndian) else null
            else -> null
        }
    }

    fun readCandidateUnsigned32(bytes: ByteArray, offset: Int, baseTypeCode: Int, size: Int, bigEndian: Boolean): Long? {
        if (baseTypeCode and BASE_TYPE_MASK != FLOAT32 || size != 4) return null
        return readU32(bytes, offset, bigEndian)
    }

    fun readUnsigned32(bytes: ByteArray, offset: Int, size: Int, bigEndian: Boolean, baseTypeCode: Int): Long? {
        if (size != 4 || baseTypeCode and BASE_TYPE_MASK != UINT32) return null
        return readU32(bytes, offset, bigEndian)
    }

    /** Byte width of one element of a supported numeric base type; null otherwise. */
    fun width(baseTypeCode: Int): Int? = when (baseTypeCode and BASE_TYPE_MASK) {
        ENUM, UINT8, SINT8, BYTE -> 1
        SINT16, UINT16 -> 2
        UINT32 -> 4
        else -> null
    }

    fun invalidSentinel(baseTypeCode: Int): Long = when (baseTypeCode and BASE_TYPE_MASK) {
        ENUM, UINT8 -> 0xffL
        SINT8 -> 0x7fL
        UINT16 -> 0xffffL
        UINT32 -> 0xffff_ffffL
        else -> Long.MIN_VALUE
    }

    fun readU16(bytes: ByteArray, offset: Int, bigEndian: Boolean): Int {
        val a = bytes[offset].toInt() and 0xff
        val b = bytes[offset + 1].toInt() and 0xff
        return if (bigEndian) (a shl 8) or b else a or (b shl 8)
    }

    fun readU32(bytes: ByteArray, offset: Int, bigEndian: Boolean): Long {
        var value = 0L
        if (bigEndian) {
            for (index in 0..3) value = (value shl 8) or (bytes[offset + index].toLong() and 0xff)
        } else {
            for (index in 3 downTo 0) value = (value shl 8) or (bytes[offset + index].toLong() and 0xff)
        }
        return value
    }

    private const val BASE_TYPE_MASK = 0x1f
    private const val ENUM = 0
    private const val UINT8 = 2
    private const val SINT8 = 1
    private const val SINT16 = 3
    private const val UINT16 = 4
    private const val UINT32 = 6
    private const val FLOAT32 = 8
    private const val BYTE = 13
}

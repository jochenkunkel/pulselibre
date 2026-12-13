package de.pulselibre.wearable.cirqa.protocol

/** Parses the FileAccess.set_flags_response result field. A missing proto3 result means success (zero). */
object CirqaSetFlagsResponseParser {
    private const val FILE_ACCESS_SERVICE = 43
    private const val SET_FLAGS_RESPONSE = 16
    private const val RESULT = 1

    fun parse(smart: ByteArray): Long? {
        val service = CirqaFileAccessItemListParser.fields(smart)
            ?.firstOrNull { it.number == FILE_ACCESS_SERVICE && it.wire == 2 }?.bytes ?: return null
        val response = CirqaFileAccessItemListParser.fields(service)
            ?.firstOrNull { it.number == SET_FLAGS_RESPONSE && it.wire == 2 }?.bytes ?: return null
        val fields = CirqaFileAccessItemListParser.fields(response) ?: return null
        return fields.firstOrNull { it.number == RESULT && it.wire == 0 }?.varint ?: 0L
    }
}

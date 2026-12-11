package de.pulselibre.wearable.cirqa.protocol

/** Parses Smart 13 device notices and builds their Connect-compatible Smart acknowledgement payload. */
object CirqaSmart13AcknowledgementPayload {
    private const val MAX_ENTRIES = 16

    /** Returns Smart{13:{6:{1:1,2:{1:type,2:1}...}}}, or null for unrelated/malformed messages. */
    fun responseSmart(requestSmart: ByteArray): ByteArray? {
        val root = CirqaFileAccessItemListParser.fields(requestSmart) ?: return null
        val core = root.singleOrNull { it.number == 13 && it.wire == 2 }?.bytes ?: return null
        val coreFields = CirqaFileAccessItemListParser.fields(core) ?: return null
        val notice = coreFields.singleOrNull { it.number == 5 && it.wire == 2 }?.bytes ?: return null
        val noticeFields = CirqaFileAccessItemListParser.fields(notice) ?: return null
        val noticeState = noticeFields.filter { it.number == 1 && it.wire == 0 }
        if (noticeState.size != 1 || noticeState.single().varint != 1L) return null
        val entries = noticeFields.filter { it.number == 2 && it.wire == 2 }
        if (entries.isEmpty() || entries.size > MAX_ENTRIES) return null
        val responseEntries = entries.map { field ->
            val entry = field.bytes ?: return null
            val entryFields = CirqaFileAccessItemListParser.fields(entry) ?: return null
            if (entryFields.count { it.number == 1 && it.wire == 0 } != 1 ||
                entryFields.any { it.number == 2 }) return null
            bytesField(2, entry + varintField(2, 1))
        }
        val body = varintField(1, 1) + responseEntries.fold(ByteArray(0)) { acc, bytes -> acc + bytes }
        return bytesField(13, bytesField(6, body))
    }

    private fun bytesField(number: Int, bytes: ByteArray): ByteArray =
        varint((number.toLong() shl 3) or 2) + varint(bytes.size.toLong()) + bytes

    private fun varintField(number: Int, value: Long): ByteArray = varint(number.toLong() shl 3) + varint(value)

    private fun varint(value: Long): ByteArray {
        var remaining = value
        val output = ArrayList<Byte>()
        do {
            val current = (remaining and 0x7f).toInt()
            remaining = remaining ushr 7
            output += (if (remaining == 0L) current else current or 0x80).toByte()
        } while (remaining != 0L)
        return output.toByteArray()
    }
}

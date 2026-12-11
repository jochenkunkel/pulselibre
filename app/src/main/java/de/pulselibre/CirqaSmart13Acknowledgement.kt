package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser

/** Connect-compatible reply to CoreService's device-initiated Smart 13 field 5 notice. */
object CirqaSmart13Acknowledgement {
    const val REQUEST_TYPE = 5043
    const val RESPONSE_TYPE = 5044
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
            CirqaFileAccessFlags.bytesField(2, entry + varintField(2, 1))
        }
        val body = varintField(1, 1) + responseEntries.joinToStringBytes()
        return CirqaFileAccessFlags.bytesField(13, CirqaFileAccessFlags.bytesField(6, body))
    }

    fun gfdiFrame(requestId: Int, responseSmart: ByteArray): ByteArray {
        require(requestId in 0..0xffff)
        require(responseSmart.isNotEmpty())
        val sizeBytes = littleEndian32(responseSmart.size)
        val body = byteArrayOf(requestId.toByte(), (requestId ushr 8).toByte()) +
            byteArrayOf(0, 0, 0, 0) + sizeBytes + sizeBytes + responseSmart
        val size = body.size + 6
        val prefix = byteArrayOf(size.toByte(), (size ushr 8).toByte(),
            RESPONSE_TYPE.toByte(), (RESPONSE_TYPE ushr 8).toByte()) + body
        val crc = GarminFrameValidator.crc16Arc(prefix)
        return prefix + byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    fun mlValue(handle: Int, requestId: Int, requestSmart: ByteArray): ByteArray? {
        require(handle in 1..127)
        val response = responseSmart(requestSmart) ?: return null
        return byteArrayOf(handle.toByte()) + GarminFileListRequest.cobs(gfdiFrame(requestId, response))
    }

    private fun littleEndian32(value: Int): ByteArray = byteArrayOf(
        value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte()
    )

    private fun varintField(number: Int, value: Long): ByteArray =
        varint(number.toLong() shl 3) + varint(value)

    private fun varint(value: Long): ByteArray {
        var remaining = value
        val output = java.io.ByteArrayOutputStream()
        do {
            val current = (remaining and 0x7f).toInt()
            remaining = remaining ushr 7
            output.write(if (remaining == 0L) current else current or 0x80)
        } while (remaining != 0L)
        return output.toByteArray()
    }

    private fun List<ByteArray>.joinToStringBytes(): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        forEach { output.write(it) }
        return output.toByteArray()
    }
}

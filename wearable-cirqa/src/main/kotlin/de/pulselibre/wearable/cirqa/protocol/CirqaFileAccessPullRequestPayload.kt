package de.pulselibre.wearable.cirqa.protocol

/** Encodes only the Smart FileAccess PullItem request payload. GFDI/COBS framing is handled outside the protocol. */
object CirqaFileAccessPullRequestPayload {
    /**
     * Builds the documented ItemReference subset (UID, type and size), explicit zero request fields, and optional
     * compression-window value. The optional value is a wire candidate and this builder makes no semantic claim.
     */
    fun smart(
        item: CirqaFileAccessItemListParser.Item,
        requestedCompressionWindow: Int? = null
    ): ByteArray {
        val reference = bytesField(1, item.uid) + bytesField(2, item.dataType) +
            varintField(3, item.dataSize)
        // MULTILINK_TRANSPORT_PIPE is enum zero. Keep explicit zero fields as emitted by the existing app builder.
        val pullRequest = bytesField(1, reference) + varintField(2, 0) + varintField(3, 0) +
            varintField(4, 0) +
            (requestedCompressionWindow?.let { varintField(5, it.toLong()) } ?: byteArrayOf())
        return bytesField(43, bytesField(1, pullRequest))
    }

    private fun bytesField(number: Int, bytes: ByteArray): ByteArray =
        varint((number.toLong() shl 3) or 2) + varint(bytes.size.toLong()) + bytes

    private fun varintField(number: Int, value: Long): ByteArray =
        varint(number.toLong() shl 3) + varint(value)

    private fun varint(value: Long): ByteArray {
        require(value >= 0)
        var remaining = value
        val out = ArrayList<Byte>()
        do {
            val byte = (remaining and 0x7f).toInt()
            remaining = remaining ushr 7
            out += (if (remaining == 0L) byte else byte or 0x80).toByte()
        } while (remaining != 0L)
        return out.toByteArray()
    }
}

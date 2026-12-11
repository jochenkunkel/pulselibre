package de.pulselibre.wearable.cirqa.protocol

/** Encodes only the Smart FileAccess ItemListRequest payload; GFDI framing and BLE transport stay outside the protocol. */
object CirqaFileAccessListRequestPayload {
    /**
     * ItemListRequest fields: session_id=1 or transaction_id=2; delta filters use fields 4 and 5.
     * Session pages carry no filter. The two cursors are mutually exclusive.
     */
    fun smart(
        sessionId: Long? = null,
        transactionId: Long? = null,
        excludeFlag: ByteArray? = null
    ): ByteArray {
        require(sessionId == null || transactionId == null) {
            "Use the active session ID or the next transaction ID, never both"
        }
        require(sessionId == null || sessionId in 0..0xffff_ffffL)
        require(transactionId == null || transactionId in 0..0xffff_ffffL)
        val request = when {
            sessionId != null -> varintField(1, sessionId)
            transactionId != null -> varintField(2, transactionId)
            else -> byteArrayOf()
        } + (if (excludeFlag != null && sessionId == null) {
            bytesField(4, excludeFlag) + bytesField(5, excludeFlag)
        } else byteArrayOf())
        return bytesField(43, bytesField(9, request))
    }

    private fun varintField(number: Int, value: Long): ByteArray {
        require(number in 1..15 && value >= 0)
        return varint((number shl 3).toLong()) + varint(value)
    }

    private fun bytesField(number: Int, value: ByteArray): ByteArray =
        varint(((number shl 3) or 2).toLong()) + varint(value.size.toLong()) + value

    private fun varint(value: Long): ByteArray {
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

package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser
import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessListRequestPayload

/**
 * OFFLINE candidate — not sent automatically, requires explicit approval.
 *
 * The item-list request uses `GDIFileAccess.Service.item_list_request`
 * (field 9), wrapped in `GDISmartProto.Smart.file_access_service` (field 43)
 * and carried by the protobuf messenger (GFDI 5043), not compact transport.
 *
 * The list request itself is read-only; marking files is a separate request ([CirqaFileAccessFlags], #171).
 */
object CirqaFileAccessListRequest {
    const val MESSAGE_TYPE = 5043
    const val ITEM_LIST_SUCCESS_STATUS = 0L

    /**
     * Listing continues only while a response has session_id.
     * next_transaction_id is returned as context for a later
     * listing/sync; it is not the cursor for the current item-list session.
     */
    fun nextPageSessionId(page: CirqaFileAccessItemListParser.ItemListPage): Long? =
        page.sessionId

    /** Smart payload encoding is owned by the pure protocol module. */
    fun smartRequest(sessionId: Long? = null, transactionId: Long? = null, excludeFlag: ByteArray? = null): ByteArray =
        CirqaFileAccessListRequestPayload.smart(sessionId, transactionId, excludeFlag)

    /** One complete, unfragmented Smart protobuf in a 5043 transport frame. */
    fun gfdiFrame(requestId: Int, smart: ByteArray = GarminFileListPagination.smartRequest()): ByteArray {
        require(requestId in 0..0xffff)
        require(smart.isNotEmpty() && smart.size <= 32 * 1024)
        val body = byteArrayOf(
            requestId.toByte(), (requestId ushr 8).toByte(),
            0, 0, 0, 0,                                  // offset u32 LE = 0
            smart.size.toByte(), (smart.size ushr 8).toByte(),
            (smart.size ushr 16).toByte(), (smart.size ushr 24).toByte(), // total
            smart.size.toByte(), (smart.size ushr 8).toByte(),
            (smart.size ushr 16).toByte(), (smart.size ushr 24).toByte()  // chunk
        ) + smart
        val size = body.size + 6
        val prefix = byteArrayOf(
            size.toByte(), (size ushr 8).toByte(),
            MESSAGE_TYPE.toByte(), (MESSAGE_TYPE ushr 8).toByte()
        ) + body
        val crc = GarminFrameValidator.crc16Arc(prefix)
        return prefix + byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    fun mlValue(
        handle: Int,
        requestId: Int,
        sessionId: Long? = null,
        transactionId: Long? = null,
        excludeFlag: ByteArray? = null
    ): ByteArray {
        require(handle in 1..127)
        return byteArrayOf(handle.toByte()) +
            GarminFileListRequest.cobs(gfdiFrame(requestId, smartRequest(sessionId, transactionId, excludeFlag)))
    }

    /** Build exactly one separate transaction-context request from a prior response. */
    fun nextTransactionMlValue(
        handle: Int,
        requestId: Int,
        page: CirqaFileAccessItemListParser.ItemListPage
    ): ByteArray? = page.nextTransactionId?.let { transactionId ->
        mlValue(handle, requestId, transactionId = transactionId)
    }

}

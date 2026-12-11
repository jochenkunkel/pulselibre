package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser
import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessPullRequestPayload

/**
 * PullItem builder used by the foreground historical sync (manual or automatic).
 *
 * Smart{ file_access_service(43) = Service{ pull_item_request(1) =
 *   PullItemDataRequest{ item(1) = a constructed ItemReference containing
 *   UID(1), data_type(2), and data_size(3), priority(2)=0, offset(4)=0,
 *   requested_compression_window(5)=optional } } }, wrapped in a GFDI 5043 frame.
 * Field 5/value 15 is an optional compression-window candidate; its meaning is
 * not established here. The product includes UID, type and size in ItemReference;
 * whether the extra fields are required is unknown.
 * Read-only: requests file data, never changes device state.
 */
object CirqaFileAccessPullRequest {
    const val MESSAGE_TYPE = 5043
    const val OBSERVED_COMPRESSION_WINDOW = 15

    fun smart(
        item: CirqaFileAccessItemListParser.Item,
        requestedCompressionWindow: Int? = null
    ): ByteArray = CirqaFileAccessPullRequestPayload.smart(item, requestedCompressionWindow)

    fun gfdiFrame(requestId: Int, smart: ByteArray): ByteArray {
        require(requestId in 0..0xffff)
        val body = byteArrayOf(
            requestId.toByte(), (requestId ushr 8).toByte(),
            0, 0, 0, 0,
            smart.size.toByte(), (smart.size ushr 8).toByte(), (smart.size ushr 16).toByte(), (smart.size ushr 24).toByte(),
            smart.size.toByte(), (smart.size ushr 8).toByte(), (smart.size ushr 16).toByte(), (smart.size ushr 24).toByte()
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
        item: CirqaFileAccessItemListParser.Item,
        requestedCompressionWindow: Int? = null
    ): ByteArray {
        require(handle in 1..127)
        return byteArrayOf(handle.toByte()) + GarminFileListRequest.cobs(
            gfdiFrame(requestId, smart(item, requestedCompressionWindow))
        )
    }

}

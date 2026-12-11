package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec

/**
 * One-shot, read-only FileSync V2 FileListRequest, based on protocol facts from
 * MIT-licensed GarminHRM600. No file flags, FileRequest, or device mutation.
 */
object GarminFileListRequest {
    /** Offline-only wire preview. CIRQA rejected this compact request with UNSUPPORTED. */
    fun gfdi(): ByteArray = gfdi(sequence = 10, counter = 1)

    /** Offline-only candidate with explicit session IDs; never transmitted automatically. */
    fun gfdi(sequence: Int, counter: Int): ByteArray {
        // Smart container field 43 (length-delimited), containing field 9
        // FileListRequest with an empty message: list all, no sync flags.
        val smart = GarminFileListPagination.smartRequest()
        // Compact kind 0x39; initial sequence=10, counter=1.
        // Offline compatibility only: active CIRQA transmission stays disabled.
        return GarminCompactTransport.frame(0x39, sequence, counter, smart)
    }

    fun cobs(data: ByteArray): ByteArray = GarminMlCobsCodec.encodeDelimited(data)

    fun mlChunks(handle: Int, mtuPayload: Int = 19): List<ByteArray> =
        mlChunks(handle, 10, 1, mtuPayload)

    /** Preview only. CIRQA rejected the earlier fixed-ID request; do not send blindly. */
    fun mlChunks(handle: Int, sequence: Int, counter: Int, mtuPayload: Int = 19): List<ByteArray> {
        require(handle in 1..255 && mtuPayload in 1..244)
        return cobs(gfdi(sequence, counter)).toList().chunked(mtuPayload).map { part ->
            byteArrayOf(handle.toByte()) + part.toByteArray()
        }
    }
}

package de.pulselibre.wearable.cirqa.protocol

/** Pure Garmin ML encoding for the bounded device-status query used by metadata refresh. */
object GarminDeviceStatusRequestEncoder {
    const val DEFAULT_ENCODED_CHUNK_SIZE = 19

    data class EncodedRequest(
        val frame: ByteArray,
        val cobs: ByteArray,
        val chunks: List<ByteArray>,
    )

    /** Encodes the Smart request, Compact frame, COBS stream, and handle-prefixed ML chunks. */
    fun encode(handle: Int, encodedChunkSize: Int = DEFAULT_ENCODED_CHUNK_SIZE): EncodedRequest {
        require(handle in 1..127)
        require(encodedChunkSize > 0)
        val smart = GarminDeviceStatusProtobuf.batteryStatusRequest()
        val frame = GarminCompactTransport.frame(kind = 0x39, sequence = 10, counter = 1, protobuf = smart)
        val cobs = GarminMlCobsCodec.encodeDelimited(frame)
        val chunks = cobs.toList().chunked(encodedChunkSize).map { part ->
            byteArrayOf(handle.toByte()) + part.toByteArray()
        }
        return EncodedRequest(frame, cobs, chunks)
    }
}

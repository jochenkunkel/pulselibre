package de.pulselibre.wearable.cirqa.protocol

/** Decodes device-status battery responses from handle-prefixed, chunked ML notifications. */
object GarminDeviceStatusResponseDecoder {
    fun cobsFrames(stream: ByteArray): List<ByteArray> = GarminMlCobsCodec.decodeDelimitedStream(stream)

    fun stripHandle(payload: ByteArray): ByteArray =
        if (payload.size > 1 && (payload[0].toInt() and 0xff) in 1..127) payload.copyOfRange(1, payload.size) else payload

    fun decode(payloads: List<ByteArray>): GarminDeviceStatusProtobuf.BatteryResponse? {
        val joined = ByteArrayOutputStreamLike()
        payloads.forEach { payload -> joined.add(stripHandle(payload)) }
        val candidates = ArrayList<ByteArray>()
        candidates.add(joined.toBytes())
        payloads.forEach { candidates.add(stripHandle(it)) }
        // A standard GFDI frame starts with its length byte, which the handle heuristic would strip.
        payloads.forEach { if (stripHandle(it).size != it.size) candidates.add(it) }

        for (candidate in candidates) {
            val frames = cobsFrames(candidate)
            val sources = if (frames.isEmpty()) listOf(candidate) else frames + candidate
            for (source in sources) {
                for (protobuf in protobufCandidates(source)) {
                    GarminDeviceStatusProtobuf.parseBatteryResponse(protobuf)?.let { return it }
                }
            }
        }
        return null
    }

    private fun protobufCandidates(frame: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        if (frame.size >= 10) {
            val high = frame[3].toInt() and 0xff
            val low = frame[2].toInt() and 0xff
            if (high and 0x80 != 0) {
                val bodySize = frame.size - 8
                if (bodySize in 1..65535) out.add(frame.copyOfRange(6, frame.size - 2))
            } else {
                val bodySize = frame.size - 6
                if (bodySize in 1..65535) out.add(frame.copyOfRange(4, frame.size - 2))
            }
            if (low == 0 && high == 0) out.add(frame.copyOfRange(6, frame.size - 2))
        }
        out.add(frame)
        return out
    }

    private class ByteArrayOutputStreamLike {
        private val data = ArrayList<Byte>()
        fun add(bytes: ByteArray) { for (byte in bytes) data.add(byte) }
        fun toBytes(): ByteArray = ByteArray(data.size) { data[it] }
    }
}

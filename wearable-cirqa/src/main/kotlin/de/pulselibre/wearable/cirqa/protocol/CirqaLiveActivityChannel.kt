package de.pulselibre.wearable.cirqa.protocol

/**
 * #791: activity status inside the continuous recording. The recorder already registers the GFDI service; this channel
 * subscribes once to Smart 30.1 (read-only) and reads 30.2 (subscribed) and 30.3 (state, sent by
 * the band as 5043) from that service. It ACKs every 5043/5044 chunk so the band does not retry, and it
 * never sends stop/save or any file command. Pure: no Bluetooth, returns the bytes to write.
 */
class CirqaLiveActivityChannel(val handle: Int) {
    data class Result(val writes: List<ByteArray>, val subscribed: Boolean, val stateCode: Int?)

    private val framer = GarminCobsStreamFramer()
    private val answers = GarminProtobufReassembler()
    private val pushes = GarminProtobufReassembler()
    var subscribeSent = false
        private set

    fun subscribeRequest(): ByteArray {
        subscribeSent = true
        return CirqaActivityStatus.mlValue(handle, REQUEST_ID)
    }

    /** [payload] is the notification without the ML handle byte. */
    fun accept(payload: ByteArray): Result {
        val writes = ArrayList<ByteArray>()
        var subscribed = false
        var state: Int? = null
        for (frame in framer.accept(payload)) {
            val verified = GarminGfdiFrameValidator.inspectVerified(frame) ?: continue
            val type = verified.messageType
            if (type != 5043 && type != 5044) continue
            val body = frame.copyOfRange(4, frame.size - 2)
            if (body.size >= 14) {
                val id = (body[0].toInt() and 255) or ((body[1].toInt() and 255) shl 8)
                val offset = (0..3).fold(0L) { n, k -> n or ((body[2 + k].toLong() and 255L) shl (8 * k)) }
                writes += CirqaLegacy5043AckCandidate.mlGattValueCandidate(handle, id, offset, type)
            }
            val message = (if (type == 5044) answers else pushes).acceptMessage(frame) ?: continue
            if (type == CirqaSmart13Acknowledgement.REQUEST_TYPE) {
                CirqaSmart13Acknowledgement.mlValue(handle, message.requestId, message.payload)?.let(writes::add)
            }
            if (CirqaActivityStatus.isSubscribed(message.payload)) subscribed = true
            CirqaActivityStatus.stateCode(message.payload)?.let { state = it }
        }
        return Result(writes, subscribed, state)
    }

    companion object { const val REQUEST_ID = 1 }
}

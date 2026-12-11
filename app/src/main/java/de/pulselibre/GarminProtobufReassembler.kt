package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminProtobufReassembler as ProtocolGarminProtobufReassembler

/** App-facing adapter for pure GFDI protobuf transport reassembly. */
class GarminProtobufReassembler(private val maxBytes: Int = 65536) {
    data class CompletedMessage(val requestId: Int, val messageType: Int, val payload: ByteArray)

    private val delegate = ProtocolGarminProtobufReassembler(maxBytes)

    val completed: Int get() = delegate.completed
    val rejected: Int get() = delegate.rejected

    fun accept(frame: ByteArray): ByteArray? = delegate.accept(frame)

    fun acceptMessage(frame: ByteArray): CompletedMessage? = delegate.acceptMessage(frame)?.let {
        CompletedMessage(it.requestId, it.messageType, it.payload)
    }

    fun reset() = delegate.reset()

    fun summary(): String = delegate.summary()
}

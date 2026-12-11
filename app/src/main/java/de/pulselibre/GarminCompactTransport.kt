package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminCompactTransport as ProtocolGarminCompactTransport

/**
 * Pure GFDI compact transport encoder, matching GarminHRM600 gfdi.py.
 * This class does not send BLE commands. CIRQA capability negotiation is pending.
 */
object GarminCompactTransport {
    fun frame(kind: Int, sequence: Int, counter: Int, protobuf: ByteArray): ByteArray =
        ProtocolGarminCompactTransport.frame(kind, sequence, counter, protobuf)

    class Ids(startSequence: Int = 10, startCounter: Int = 1) {
        private val delegate = ProtocolGarminCompactTransport.Ids(startSequence, startCounter)
        val sequence: Int get() = delegate.sequence
        val counter: Int get() = delegate.counter
        fun next(): Pair<Int, Int> = delegate.next()
    }
}

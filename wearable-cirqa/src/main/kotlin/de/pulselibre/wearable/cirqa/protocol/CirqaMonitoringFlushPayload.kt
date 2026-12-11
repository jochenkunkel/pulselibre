package de.pulselibre.wearable.cirqa.protocol

/** Pure Smart-protobuf payload and answer-shape helpers for monitoring flush. */
object CirqaMonitoringFlushPayload {
    const val SMART_FIELD = 47

    /** Smart{47: {3: {1: 0}}}. */
    fun smart(): ByteArray = byteArrayOf(0xFA.toByte(), 0x02, 0x04, 0x1A, 0x02, 0x08, 0x00)

    /** True for the band's answer Smart{47:{4:{...}}}. */
    fun isResponse(smart: ByteArray): Boolean {
        val outer = CirqaFileAccessItemListParser.fields(smart) ?: return false
        val service = outer.firstOrNull { it.number == SMART_FIELD && it.wire == 2 }?.bytes ?: return false
        return CirqaFileAccessItemListParser.fields(service)?.any { it.number == 4 && it.wire == 2 } == true
    }
}

package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaFileAccessItemListParser

/**
 * The bounded sync may send `Smart{47:{3:{1:0}}}`. The band response is
 * `Smart{47:{4:{1:0}}}`; a resulting monitoring file is announced through
 * FileAccess 12 and pulled read-only.
 *
 * The expected effect is for the band to close current monitoring data into a
 * file and announce it. Semantics beyond this remain undocumented; no flags,
 * archive or delete are involved. Sent at most once per sync session.
 */
object CirqaMonitoringFlushRequest {
    const val SMART_FIELD = 47

    /** Smart{47: {3: {1: 0}}} */
    fun smart(): ByteArray = byteArrayOf(0xFA.toByte(), 0x02, 0x04, 0x1A, 0x02, 0x08, 0x00)

    fun mlValue(handle: Int, requestId: Int): ByteArray {
        require(handle in 1..127)
        return byteArrayOf(handle.toByte()) +
            GarminFileListRequest.cobs(CirqaFileAccessListRequest.gfdiFrame(requestId, smart()))
    }

    /** True for the band's answer Smart{47:{4:{...}}}. */
    fun isResponse(smart: ByteArray): Boolean {
        val outer = CirqaFileAccessItemListParser.fields(smart) ?: return false
        val service = outer.firstOrNull { it.number == SMART_FIELD && it.wire == 2 }?.bytes ?: return false
        return CirqaFileAccessItemListParser.fields(service)?.any { it.number == 4 && it.wire == 2 } == true
    }
}

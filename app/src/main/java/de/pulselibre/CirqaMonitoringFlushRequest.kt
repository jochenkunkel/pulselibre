package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaMonitoringFlushPayload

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
    const val SMART_FIELD = CirqaMonitoringFlushPayload.SMART_FIELD

    /** Smart{47: {3: {1: 0}}} */
    fun smart(): ByteArray = CirqaMonitoringFlushPayload.smart()

    fun mlValue(handle: Int, requestId: Int): ByteArray {
        require(handle in 1..127)
        return byteArrayOf(handle.toByte()) +
            GarminFileListRequest.cobs(CirqaFileAccessListRequest.gfdiFrame(requestId, smart()))
    }

    /** True for the band's answer Smart{47:{4:{...}}}. */
    fun isResponse(smart: ByteArray): Boolean {
        return CirqaMonitoringFlushPayload.isResponse(smart)
    }
}

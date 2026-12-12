package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminFileListPagination as ProtocolGarminFileListPagination

/** App-facing adapter for pure FileList pagination request encoding. */
object GarminFileListPagination {
    fun smartRequest(cursorId: Long? = null, startPageId: Long? = null): ByteArray =
        ProtocolGarminFileListPagination.smartRequest(cursorId, startPageId)

    fun gfdi(sequence: Int, counter: Int, cursorId: Long? = null, startPageId: Long? = null): ByteArray =
        ProtocolGarminFileListPagination.gfdi(sequence, counter, cursorId, startPageId)
}

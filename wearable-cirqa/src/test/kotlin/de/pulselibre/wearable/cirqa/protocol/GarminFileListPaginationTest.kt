package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class GarminFileListPaginationTest {
    @Test
    fun unfilteredRequestMatchesExistingWireFixture() {
        val smart = byteArrayOf(0xda.toByte(), 0x02, 0x02, 0x4a, 0x00)
        assertContentEquals(smart, GarminFileListPagination.smartRequest())
        val frame = GarminFileListPagination.gfdi(10, 1)
        assertContentEquals(GarminCompactTransport.frame(0x39, 10, 1, smart), frame)
        assertNotNull(GarminGfdiFrameValidator.inspectVerified(frame))
    }

    @Test
    fun cursorAndPageAreSeparateRequests() {
        assertContentEquals(
            byteArrayOf(0xda.toByte(), 0x02, 0x04, 0x4a, 0x02, 0x08, 0x7f),
            GarminFileListPagination.smartRequest(cursorId = 127)
        )
        assertContentEquals(
            byteArrayOf(0xda.toByte(), 0x02, 0x05, 0x4a, 0x03, 0x10, 0x80.toByte(), 0x01),
            GarminFileListPagination.smartRequest(startPageId = 128)
        )
    }

    @Test
    fun disallowsAmbiguousOrNegativePagination() {
        assertFailsWith<IllegalArgumentException> { GarminFileListPagination.smartRequest(cursorId = 1, startPageId = 2) }
        assertFailsWith<IllegalArgumentException> { GarminFileListPagination.smartRequest(cursorId = -1) }
        assertFailsWith<IllegalArgumentException> { GarminFileListPagination.smartRequest(startPageId = -1) }
    }
}

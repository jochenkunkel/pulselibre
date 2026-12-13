package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminFileListPagination

import org.junit.Assert.*
import org.junit.Test

class GarminFileListSessionIdsTest {
    @Test fun sessionIdsAreEncodedInCompactEnvelope() {
        val bytes = GarminFileListPagination.gfdi(11, 0x01ef)
        assertNotNull(GarminFrameValidator.inspectVerified(bytes))
        assertEquals(0x39, bytes[2].toInt() and 255)
        assertEquals(0x8b, bytes[3].toInt() and 255)
        assertEquals(0xef, bytes[4].toInt() and 255)
        assertEquals(0x01, bytes[5].toInt() and 255)
    }

    @Test fun invalidIdsAreRejectedBeforeEncoding() {
        try {
            GarminFileListPagination.gfdi(0, 1)
            fail("invalid sequence accepted")
        } catch (_: IllegalArgumentException) { }
        try {
            GarminFileListPagination.gfdi(10, 65536)
            fail("invalid counter accepted")
        } catch (_: IllegalArgumentException) { }
    }
}

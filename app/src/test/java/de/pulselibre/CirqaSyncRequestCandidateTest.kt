package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.CirqaSyncRequest
import de.pulselibre.wearable.cirqa.protocol.GarminMlCobsCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CirqaSyncRequestCandidateTest {
    @Test
    fun prefixesProtocolFrameWithNegotiatedHandle() {
        val mlValue = CirqaSyncRequestCandidate.mlValue(handle = 9, requestId = 7)
        assertEquals(9, mlValue.first().toInt())
        val frame = GarminMlCobsCodec.decodeFrame(mlValue.copyOfRange(2, mlValue.size - 1))
        assertArrayEquals(CirqaSyncRequest.gfdiFrame(7), frame)
    }

    @Test
    fun rejectsInvalidHandle() {
        assertThrows(IllegalArgumentException::class.java) { CirqaSyncRequestCandidate.mlValue(0, 7) }
        assertThrows(IllegalArgumentException::class.java) { CirqaSyncRequestCandidate.mlValue(128, 7) }
    }
}

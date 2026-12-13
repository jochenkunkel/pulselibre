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
        val frames = GarminMlCobsCodec.decodeDelimitedStream(mlValue.copyOfRange(1, mlValue.size))
        assertEquals(1, frames.size)
        assertArrayEquals(CirqaSyncRequest.gfdiFrame(7), frames.single())
    }

    @Test
    fun rejectsInvalidHandle() {
        assertThrows(IllegalArgumentException::class.java) { CirqaSyncRequestCandidate.mlValue(0, 7) }
        assertThrows(IllegalArgumentException::class.java) { CirqaSyncRequestCandidate.mlValue(128, 7) }
    }
}

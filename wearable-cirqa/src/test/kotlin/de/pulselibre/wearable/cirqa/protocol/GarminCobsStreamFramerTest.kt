package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class GarminCobsStreamFramerTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun decodesSingleFrameWithEmbeddedZero() {
        val out = GarminCobsStreamFramer().accept(b(3, 0x11, 0x22, 2, 0x33, 0))
        assertEquals(1, out.size)
        assertContentEquals(b(0x11, 0x22, 0, 0x33), out[0])
    }

    @Test
    fun reassemblesFrameSplitAcrossChunks() {
        val framer = GarminCobsStreamFramer()
        assertEquals(0, framer.accept(b(3, 0x11)).size)
        assertEquals(0, framer.accept(b(0x22, 2)).size)
        val out = framer.accept(b(0x33, 0))
        assertContentEquals(b(0x11, 0x22, 0, 0x33), out.single())
    }

    @Test
    fun splitsCoalescedFramesAndIgnoresEmptyOnes() {
        val out = GarminCobsStreamFramer().accept(b(2, 0x11, 0, 0, 2, 0x22, 0))
        assertEquals(listOf(listOf<Byte>(0x11), listOf<Byte>(0x22)), out.map { it.toList() })
    }

    @Test
    fun rejectsInvalidFrameAndKeepsGoing() {
        val framer = GarminCobsStreamFramer()
        val out = framer.accept(b(9, 0x11, 0, 2, 0x22, 0))
        assertEquals(1, framer.rejected)
        assertEquals(1, framer.framesDecoded)
        assertContentEquals(b(0x22), out.single())
    }

    @Test
    fun rejectsOversizedFrameWithoutUnboundedGrowth() {
        val framer = GarminCobsStreamFramer(maxFrameBytes = 256)
        framer.accept(ByteArray(1000) { 1 })
        assertEquals(3, framer.rejected)
    }

    @Test
    fun resetDropsPartialFrame() {
        val framer = GarminCobsStreamFramer()
        framer.accept(b(3, 0x11))
        framer.reset()
        assertEquals(0, framer.accept(b(0)).size)
    }

    @Test
    fun rejectsTooSmallLimit() {
        val rejected = runCatching { GarminCobsStreamFramer(10) }.isFailure
        assertEquals(true, rejected)
    }
}

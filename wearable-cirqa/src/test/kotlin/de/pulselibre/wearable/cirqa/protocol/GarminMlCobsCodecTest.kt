package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class GarminMlCobsCodecTest {
    @Test
    fun preservesCurrentDelimitedEncodingForEdgeCases() {
        assertContentEquals(byteArrayOf(0, 0), GarminMlCobsCodec.encodeDelimited(byteArrayOf()))
        assertContentEquals(byteArrayOf(0, 1, 1, 0), GarminMlCobsCodec.encodeDelimited(byteArrayOf(0)))
        assertContentEquals(
            byteArrayOf(0, 3, 1, 2, 2, 3, 0),
            GarminMlCobsCodec.encodeDelimited(byteArrayOf(1, 2, 0, 3))
        )
        val fullRun = ByteArray(254) { 0x7f }
        val encoded = GarminMlCobsCodec.encodeDelimited(fullRun)
        // Leading delimiter + 0xFF code + 254 data bytes + trailing delimiter; no extra 0x01 block.
        assertEquals(257, encoded.size)
        assertEquals(0xff.toByte(), encoded[1])
        assertEquals(0x7f, encoded[256 - 1].toInt())
        assertEquals(0, encoded.last().toInt())
        assertContentEquals(fullRun, GarminMlCobsCodec.decodeDelimitedStream(encoded).single())
    }

    @Test
    fun decodesConcatenatedFramesAndSkipsPadding() {
        val first = GarminMlCobsCodec.encodeDelimited(byteArrayOf(1, 2, 3))
        val second = GarminMlCobsCodec.encodeDelimited(byteArrayOf(9))
        assertEquals(
            listOf(byteArrayOf(1, 2, 3).toList(), byteArrayOf(9).toList()),
            GarminMlCobsCodec.decodeDelimitedStream(byteArrayOf(0) + first + second + byteArrayOf(0, 0)).map { it.toList() }
        )
    }

    @Test
    fun decodesSingleFrameAndRejectsMalformedRuns() {
        val raw = byteArrayOf(1, 0, 2, 3)
        val encoded = GarminMlCobsCodec.encodeDelimited(raw).copyOfRange(1, GarminMlCobsCodec.encodeDelimited(raw).lastIndex)
        assertContentEquals(raw, GarminMlCobsCodec.decodeFrame(encoded))
        assertEquals(null, GarminMlCobsCodec.decodeFrame(byteArrayOf(4, 1)))
    }

    @Test
    fun streamDecodingRestoresZeroBytesInsideFrames() {
        val withZeros = byteArrayOf(0x14, 0, 0xb3.toByte(), 0x13, 0, 0, 1, 0)
        val gfdiLike = ByteArray(300) { (it % 7).toByte() }
        val stream = GarminMlCobsCodec.encodeDelimited(withZeros) + GarminMlCobsCodec.encodeDelimited(gfdiLike)
        val frames = GarminMlCobsCodec.decodeDelimitedStream(stream)
        assertContentEquals(withZeros, frames[0])
        assertContentEquals(gfdiLike, frames[1])
        assertEquals(2, frames.size)
    }
}

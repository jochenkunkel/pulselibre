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
        assertEquals(258, encoded.size)
        assertEquals(0xff.toByte(), encoded[1])
        assertEquals(1, encoded[256].toInt())
        assertEquals(0, encoded.last().toInt())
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
        val encoded = encodeDelimited(raw).copyOfRange(1, encodeDelimited(raw).lastIndex)
        assertContentEquals(raw, GarminMlCobsCodec.decodeFrame(encoded))
        assertEquals(null, GarminMlCobsCodec.decodeFrame(byteArrayOf(4, 1)))
    }
}

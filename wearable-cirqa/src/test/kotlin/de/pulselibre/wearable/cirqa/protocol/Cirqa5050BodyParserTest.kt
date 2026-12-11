package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Cirqa5050BodyParserTest {
    @Test
    fun parsesUnsignedLengthBitmapAndTail() {
        assertNull(Cirqa5050BodyParser.parse(byteArrayOf()))
        val empty = Cirqa5050BodyParser.parse(byteArrayOf(0))!!
        assertEquals(0, empty.declaredBitmapBytes)
        assertContentEquals(byteArrayOf(), empty.bitmap)
        assertEquals(0, empty.tailBytes)

        val parsed = Cirqa5050BodyParser.parse(byteArrayOf(2, 8, 16, 99, 100))!!
        assertContentEquals(byteArrayOf(8, 16), parsed.bitmap)
        assertEquals(2, parsed.tailBytes)
        assertNull(Cirqa5050BodyParser.parse(byteArrayOf(3, 1, 2)))
        assertNull(Cirqa5050BodyParser.parse(byteArrayOf(255.toByte(), 1)))
    }
}

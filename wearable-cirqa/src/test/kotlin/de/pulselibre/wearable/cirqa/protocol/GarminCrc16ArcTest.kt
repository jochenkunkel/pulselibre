package de.pulselibre.wearable.cirqa.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GarminCrc16ArcTest {
    @Test
    fun matchesCrc16ArcReferenceCheckValueAndRanges() {
        assertEquals(0xbb3d, GarminCrc16Arc.compute("123456789".encodeToByteArray()))
        assertEquals(0, GarminCrc16Arc.compute(byteArrayOf()))
        assertEquals(GarminCrc16Arc.compute(byteArrayOf(2, 3)), GarminCrc16Arc.compute(byteArrayOf(1, 2, 3, 4), 1, 2))
        assertFailsWith<IllegalArgumentException> { GarminCrc16Arc.compute(byteArrayOf(1), -1, 1) }
        assertFailsWith<IllegalArgumentException> { GarminCrc16Arc.compute(byteArrayOf(1), 0, 2) }
    }
}

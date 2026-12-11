package de.pulselibre

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class ScaleMarkerTest {
    @Test fun triangleSitsAboveTheTipAndIsCentredOnTheValue() {
        // density 2: 12 dp wide, 10 dp high
        assertArrayEquals(floatArrayOf(88f, 10f, 112f, 10f, 100f, 30f), ScaleMarker.triangle(100f, 30f, 2f), 0.001f)
    }
}

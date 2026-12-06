package de.pulselibre.activities

import org.junit.Assert.assertEquals
import org.junit.Test

class DescentTextTest {
    @Test fun zeroDescentHasNoMinusSign() {
        assertEquals("0 m", descentText(0))
        assertEquals("−12 m", descentText(12))
    }
}

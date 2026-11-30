package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartFrameTest {
    @Test fun roundSteps() {
        assertEquals(10.0, ChartFrame.niceStep(7.0), 0.0)
        assertEquals(2.5, ChartFrame.niceStep(2.1), 0.0)
        assertEquals(listOf(-10.0, -5.0, 0.0, 5.0, 10.0), ChartFrame.ticks(-10.0, 10.0))
        assertEquals(listOf(0.0, 0.25, 0.5, 0.75, 1.0), ChartFrame.ticks(0.0, 1.0))
    }

    @Test fun boundariesAndInvalidRanges() {
        assertTrue(ChartFrame.ticks(61.0, 87.0).all { it in 61.0..87.0 })
        assertTrue(ChartFrame.ticks(1.0, 1.0).isEmpty())
        assertTrue(ChartFrame.ticks(Double.NaN, 2.0).isEmpty())
    }

    @Test fun touchFractionIsBounded() {
        assertEquals(0f, ChartFrame.fractionAt(0f, 20f, 100f), 0f)
        assertEquals(0.5f, ChartFrame.fractionAt(60f, 20f, 100f), 0f)
        assertEquals(1f, ChartFrame.fractionAt(120f, 20f, 100f), 0f)
        assertEquals(0f, ChartFrame.fractionAt(120f, 20f, 20f), 0f)
    }
}

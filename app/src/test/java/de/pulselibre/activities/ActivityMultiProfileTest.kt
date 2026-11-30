package de.pulselibre.activities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityMultiProfileTest {
    @Test fun normalizationKeepsRealValuesAndStableBounds() {
        val s = ActivityMultiProfile.Series("SpO2", "%", 0, listOf(
            ActivityMultiProfile.Point(0.0, 96.0, 0), ActivityMultiProfile.Point(1.0, 99.0, 0)))
        assertEquals(96.0, s.low, 0.001)
        assertEquals(99.0, s.high, 0.001)
        assertTrue(s.normalized(99.0) > s.normalized(96.0))
        assertTrue(s.normalized(99.0) <= 100.0)
    }

    @Test fun missingReadingsAreNotInventedAndGapsSplitRuns() {
        val start = 1_700_000_000_000L
        val rows = listOf(start to 80.0, start + 30_000 to 85.0, start + 120_000 to 90.0,
            start + 125_000 to 0.0, start + 180_000 to Double.NaN)
        val points = ActivityMultiProfile.measurements(rows, start, start + 200_000, 30.0, 240.0)
        assertEquals(3, points.size)
        assertEquals(0, points[0].run)
        assertEquals(0, points[1].run)
        assertEquals(1, points[2].run)
    }

    @Test fun constantSeriesHasFiniteNormalization() {
        val s = ActivityMultiProfile.Series("HR", "bpm", 0, listOf(ActivityMultiProfile.Point(0.0, 110.0, 0)))
        assertTrue(s.normalized(110.0).isFinite())
    }
}

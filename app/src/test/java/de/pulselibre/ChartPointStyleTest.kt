package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test

class ChartPointStyleTest {
    @Test fun affectedOverviewPointsUseTenPercentOfOriginalRadii() {
        for (density in listOf(1f, 2f, 3f)) {
            assertEquals(2f * density * 0.1f, ChartPointStyle.historyMedianRadius(density), 0.0001f)
            assertEquals(3.4f * density * 0.1f, ChartPointStyle.historyMeanRadius(density), 0.0001f)
            assertEquals(1.6f * density * 0.1f, ChartPointStyle.timelineRadius(density), 0.0001f)
        }
        assertEquals(3.4f / 2f,
            ChartPointStyle.historyMeanRadius(1f) / ChartPointStyle.historyMedianRadius(1f), 0.0001f)
    }
}

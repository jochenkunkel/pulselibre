package de.pulselibre

import de.pulselibre.StressRanges.Range
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StressRangesTest {
    @Test fun rangesFollowTheVendorLimits() {
        assertEquals(Range.REST, StressRanges.of(25)); assertEquals(Range.LOW, StressRanges.of(26))
        assertEquals(Range.MEDIUM, StressRanges.of(75)); assertEquals(Range.HIGH, StressRanges.of(76))
        assertNull(StressRanges.of(-1)); assertNull(StressRanges.of(-2)); assertNull(StressRanges.of(101))
    }

    @Test fun sharesCountOnlyValidValuesAndSumToHundred() {
        val s = StressRanges.shares(listOf(10, 20, 30, -2, 60, -1, 90, 200))!!
        assertEquals(mapOf(Range.REST to 40, Range.LOW to 20, Range.MEDIUM to 20, Range.HIGH to 20), s)
        val thirds = StressRanges.shares(listOf(1, 30, 60))!!
        assertEquals(100, thirds.values.sum())
        assertNull(StressRanges.shares(listOf(-1, -2)))
    }
}

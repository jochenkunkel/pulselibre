package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test

class ChartGapsTest {
    @Test fun missingRunsUpToTheLastIndex() {
        val v = listOf(1.0, null, null, 2.0, null, 3.0, null, null)
        assertEquals(listOf(1 until 3, 4 until 5, 6..6), ChartGaps.missingRuns(v, lastIndex = 6))
        assertEquals(listOf(1 until 3, 4 until 5, 6..7), ChartGaps.missingRuns(v))
        assertEquals(emptyList<IntRange>(), ChartGaps.missingRuns(listOf(1.0, 2.0)))
    }
}

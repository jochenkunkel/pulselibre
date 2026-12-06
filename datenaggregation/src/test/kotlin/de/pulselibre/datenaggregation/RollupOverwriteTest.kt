package de.pulselibre.datenaggregation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RollupOverwriteTest {
    private val h = 3_600_000L

    @Test fun emptyOrSameShapeWithFewerValuesMayBeReplaced() {
        assertTrue(RollupOverwrite.mayReplace(false, 0, h, 5, emptyList()))
        assertTrue(RollupOverwrite.mayReplace(false, 0, h, 5, listOf(StoredRollup(0, h, 5))))
        assertTrue(RollupOverwrite.mayReplace(false, 0, h, 5, listOf(StoredRollup(h, 2 * h, 99)))) // adjacent, no overlap
    }

    @Test fun frozenMoreValuesOrOtherShapeAreKept() {
        assertFalse(RollupOverwrite.mayReplace(true, 0, h, 5, emptyList()))
        assertFalse(RollupOverwrite.mayReplace(false, 0, h, 5, listOf(StoredRollup(0, h, 6))))
        assertFalse(RollupOverwrite.mayReplace(false, 0, h, 5, listOf(StoredRollup(-h / 2, h / 2, 1)))) // DST-shifted bucket
    }
}

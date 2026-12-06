package de.pulselibre.activities

import org.junit.Assert.assertEquals
import org.junit.Test

/** #1025: synthetic samples only. */
class ActivityShareImageTest {
    @Test fun movingToStandstillIsAVerticalStepOnTheSameLine() {
        val v = ActivityShareImage.runVertices(listOf(0.0, 1.0, 2.0), listOf(6.0, 0.0, 0.0), listOf(false, true, true))
        assertEquals(listOf(0.0 to 6.0, 1.0 to 6.0, 1.0 to 0.0, 2.0 to 0.0), v)
    }

    @Test fun standstillToMovingRisesVertically() {
        val v = ActivityShareImage.runVertices(listOf(0.0, 1.0), listOf(0.0, 5.0), listOf(true, false))
        assertEquals(listOf(0.0 to 0.0, 1.0 to 0.0, 1.0 to 5.0), v)
    }

    @Test fun severalStopsKeepEveryStep() {
        val v = ActivityShareImage.runVertices(listOf(0.0, 1.0, 2.0, 3.0), listOf(4.0, 0.0, 5.0, 0.0), listOf(false, true, false, true))
        assertEquals(7, v.size)
        assertEquals(listOf(1.0 to 4.0, 2.0 to 0.0, 3.0 to 5.0), listOf(v[1], v[3], v[5]))
    }

    @Test fun movingOnlyHasNoExtraVertices() {
        assertEquals(3, ActivityShareImage.runVertices(listOf(0.0, 1.0, 2.0), listOf(3.0, 4.0, 5.0), listOf(false, false, false)).size)
    }

    @Test fun initialsComeOnlyFromTheName() {
        assertEquals("AB", ActivityShareImage.initials(" anna  berg "))
        assertEquals("C", ActivityShareImage.initials("Chris"))
        assertEquals("", ActivityShareImage.initials(null))
    }
}

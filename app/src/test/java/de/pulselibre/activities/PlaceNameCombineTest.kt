package de.pulselibre.activities

import de.pulselibre.activities.PlaceNameLookup.Answer
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaceNameCombineTest {
    @Test fun sameAreaTwiceNamesTheArea() =
        assertEquals("Forstenrieder Park", PlaceNameLookup.combine(listOf(Answer("Forstenrieder Park", "Neuried"), Answer("Forstenrieder Park", "Forstenried"), Answer(null, "Forstenried"), Answer(null, "Forstenried"), Answer(null, "Forstenried"))).area)

    @Test fun differentLocalitiesGiveBetween() {
        val p = PlaceNameLookup.combine(listOf(Answer(null, "Neuried"), Answer(null, "Neuried"), Answer(null, "Neuried"), Answer(null, "Forstenried"), Answer(null, "Forstenried")))
        assertEquals(listOf(null, "Neuried", "Forstenried"), listOf(p.area, p.from, p.to))
    }

    @Test fun roundTripGivesOneLocality() {
        val p = PlaceNameLookup.combine(listOf(Answer(null, "Neuried"), Answer("Herrenwald", "Neuried"), Answer(null, "Neuried"), Answer(null, "Neuried"), Answer(null, "Neuried")))
        assertEquals(listOf(null, "Neuried", null), listOf(p.area, p.from, p.to))
    }
}

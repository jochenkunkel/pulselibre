package de.pulselibre.gamification

import de.pulselibre.gamification.MedalArtworkData.artwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic structure checks for the build-time converted PR #1380 medal artwork. */
class MedalArtworkDataTest {
    @Test fun stableTierIdsAndRanksMatchManifest() {
        assertEquals(listOf("gold", "silver", "bronze"), MedalArtworkData.tiers)
        assertEquals(1, artwork("gold")!!.rank)
        assertEquals(2, artwork("silver")!!.rank)
        assertEquals(3, artwork("bronze")!!.rank)
        assertNull(artwork("none"))
        assertNull(artwork("unknown"))
        assertEquals("gold.svg", artwork("gold")!!.sourceAsset)
        assertEquals("silver.svg", artwork("silver")!!.sourceAsset)
        assertEquals("bronze.svg", artwork("bronze")!!.sourceAsset)
    }

    @Test fun paletteMatchesExistingSharePalette() {
        val palette = MedalArtworkData.palette
        assertEquals(0xFF170D2B.toInt(), palette.background)
        assertEquals(0xFF40105E.toInt(), palette.glow)
        assertEquals(0xFF65F5AC.toInt(), palette.mint)
        assertEquals(0xFFF7F5FF.toInt(), palette.ink)
        assertEquals(0xFFFF872D.toInt(), palette.orange)
    }

    @Test fun everyTierHasConvertedShapesWithValidPathsAndGradients() {
        for (tierId in MedalArtworkData.tiers) {
            val art = artwork(tierId)!!
            assertEquals(352f, art.viewBoxWidth, 0f)
            assertEquals(352f, art.viewBoxHeight, 0f)
            assertTrue("$tierId needs shapes", art.shapes.size >= 10)
            assertTrue(art.shapes.any { it.fillGradient != null || it.strokeGradient != null })
            assertTrue(art.shapes.any { it.dash != null })
            assertTrue(art.shapes.any { it.strokeCap == "round" })
            for (shape in art.shapes) {
                assertTrue("blank path in $tierId", shape.pathData.isNotBlank())
                assertTrue("stroke width must be positive", shape.strokeWidth > 0f)
                shape.dash?.forEach { assertTrue(it > 0f) }
                listOfNotNull(shape.fillGradient, shape.strokeGradient).forEach { gradient ->
                    assertTrue(gradient.stops.size >= 2)
                    assertTrue(gradient.type == "linear" || gradient.type == "radial")
                    assertTrue(gradient.stops.zipWithNext().all { (a, b) -> b.offset >= a.offset })
                    if (gradient.type == "radial") assertTrue(gradient.radius > 0f)
                }
            }
        }
    }

    @Test fun tierGradientsUseOriginalDesignColours() {
        val gold = artwork("gold")!!
        val goldStops = gold.shapes.flatMap { listOfNotNull(it.fillGradient, it.strokeGradient) }.flatMap { it.stops }.map { it.color }.toSet()
        assertTrue(0xFFFFF1A8.toInt() in goldStops)
        assertTrue(0xFFE8A83B.toInt() in goldStops)
        assertTrue(0xFF81501C.toInt() in goldStops)
        val silver = artwork("silver")!!
        val silverStops = silver.shapes.flatMap { listOfNotNull(it.fillGradient, it.strokeGradient) }.flatMap { it.stops }.map { it.color }.toSet()
        assertTrue(0xFFF7F5FF.toInt() in silverStops)
        assertTrue(0xFFB8C6E0.toInt() in silverStops)
        assertTrue(0xFF596783.toInt() in silverStops)
        val bronze = artwork("bronze")!!
        val bronzeStops = bronze.shapes.flatMap { listOfNotNull(it.fillGradient, it.strokeGradient) }.flatMap { it.stops }.map { it.color }.toSet()
        assertTrue(0xFFFFD1A5.toInt() in bronzeStops)
        assertTrue(0xFFC77B49.toInt() in bronzeStops)
        assertTrue(0xFF713D30.toInt() in bronzeStops)
        assertNotNull(gold)
    }
}

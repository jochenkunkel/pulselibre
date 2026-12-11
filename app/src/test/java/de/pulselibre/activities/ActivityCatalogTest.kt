package de.pulselibre.activities

import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityCatalogTest {
    private val min = 60_000L

    @Test fun trackJoinsTheOverlappingSessionOnce() {
        // S10 28.11.2026 shape: band session 17:28:14 + 5396 s, phone track 17:28:41 .. 18:59:49
        val band = BandSession(startMs = 0, durationSeconds = 5396.0, avgHeartRate = 105.0)
        val track = PositionSession(3, 27_000, 5_468_000, null)
        val other = BandSession(startMs = 10 * 3600_000L, durationSeconds = 600.0)
        val out = ActivityCatalog.merge(listOf(band, other), listOf(track), 20 * 3600_000L)
        assertEquals(2, out.size)
        assertEquals("band:${other.startMs}", out[0].key)
        assertEquals(track, out[1].track)
        assertEquals("band:0", out[1].key)
    }

    @Test fun onlyFinishedEntriesUnderOneMinuteAreShort() {
        assertTrue(ActivityCatalog.isShort(ActivityEntry(BandSession(0, 4.0), null)))
        assertTrue(!ActivityCatalog.isShort(ActivityEntry(BandSession(0, 60.0), null)))
        assertTrue(ActivityCatalog.isShort(ActivityEntry(null, PositionSession(1, 0, 30_000, null))))
        assertTrue(!ActivityCatalog.isShort(ActivityEntry(null, PositionSession(1, 0, null, null)))) // still recording
    }

    @Test fun smallOverlapStaysSeparate() {
        val band = BandSession(0, 600.0)
        val track = PositionSession(1, 9 * min, 40 * min, null) // 1 of 10 band minutes overlaps
        val out = ActivityCatalog.merge(listOf(band), listOf(track), 50 * min)
        assertEquals(2, out.size)
        assertTrue(out.any { it.band == null && it.key == "gps:${9 * min}" })
    }

    @Test fun duplicateSessionRowsCollapse() {
        val out = ActivityCatalog.merge(listOf(BandSession(5, 60.0), BandSession(5, 60.0)), emptyList(), 0)
        assertEquals(1, out.size)
    }

    private fun walk(n: Int, metersPerStep: Double, stepMs: Long = 5_000): List<PositionPoint> =
        (0 until n).map { i -> PositionPoint(1_000L + i * stepMs, 47.0 + i * metersPerStep / 111_195.0, 9.0, accuracyMeters = 4f) }

    @Test fun walkingPaceIsOnlyASuggestion() {
        assertEquals(ActivityType.WALKING, ActivityTypeSuggestion.suggest(walk(60, 6.0)))   // 1.2 m/s
        assertEquals(ActivityType.RUNNING, ActivityTypeSuggestion.suggest(walk(60, 15.0)))  // 3 m/s
        assertEquals(ActivityType.CYCLING, ActivityTypeSuggestion.suggest(walk(60, 40.0)))   // 8 m/s = 29 km/h
        assertNull(ActivityTypeSuggestion.suggest(walk(5, 6.0)))                             // too little data
    }

    @Test fun coarseFixesAndJumpsDoNotColourTheTrack() {
        val pts = walk(30, 6.0) + PositionPoint(200_000, 48.0, 9.0, accuracyMeters = 300f)
        val segs = TrackSpeeds.segments(pts)
        assertEquals(29, segs.size)
        assertTrue(segs.all { it.speedMps in 1.0..1.4 })
        assertNull("uniform speed -> single colour", TrackSpeeds.scale(segs))
    }

    @Test fun colourRampRunsFromBlueToRed() {
        assertEquals(0xFF2F6BFF.toInt(), TrackSpeeds.color(1.0, 1.0 to 5.0))
        assertEquals(0xFFE53935.toInt(), TrackSpeeds.color(9.0, 1.0 to 5.0))
    }

    @Test fun smoothingRemovesJitterButKeepsRealChanges() {
        // alternating 4 m / 8 m steps every 5 s (jitter around 1.2 m/s), then a fast part at 3 m/s
        val pts = ArrayList<PositionPoint>(); var lat = 47.0
        for (i in 0 until 40) { pts += PositionPoint(1_000L + i * 5_000, lat, 9.0, accuracyMeters = 4f); lat += (if (i % 2 == 0) 4.0 else 8.0) / 111_195.0 }
        for (i in 40 until 70) { pts += PositionPoint(1_000L + i * 5_000, lat, 9.0, accuracyMeters = 4f); lat += 15.0 / 111_195.0 }
        val s = TrackSpeeds.smoothed(pts)
        val calm = s.subList(5, 30).map { it.speedMps }
        assertTrue(calm.maxOrNull()!! - calm.minOrNull()!! < 0.15)
        assertTrue(s[60].speedMps > 2.8)
    }

    @Test fun fitSportCodesMapOnlyKnownTypes() {
        assertEquals(11, FitSportType.of(11))
        assertEquals(1, FitSportType.of(1))
        assertNull(FitSportType.of(10))  // training (CIRQA default 10/130): the track decides
        assertEquals(4, FitSportType.of(4)) // #812: the FIT code is the sport
        assertNull(FitSportType.of(null)); assertNull(FitSportType.of(0))
    }

    @Test fun unknownAccuracyIsNotPrecise() {
        // #803/5: points without accuracy are kept as raw data but never count as precise for speed/colour
        val noAcc = (0 until 30).map { i -> PositionPoint(1_000L + i * 5_000, 47.0 + i * 6.0 / 111_195.0, 9.0) }
        assertTrue(TrackSpeeds.segments(noAcc).isEmpty())
    }

    /** #812: stored choices of the former 7-entry picker are read as their FIT sport; new ones as "sport:<id>". */
    @Test fun legacyTypeChoicesMigrateToSportIds() {
        assertEquals(11, ActivityTypeStore.parse("WALKING"))
        assertEquals(2, ActivityTypeStore.parse("CYCLING"))
        assertEquals(0, ActivityTypeStore.parse("OTHER"))
        assertNull(ActivityTypeStore.parse("UNKNOWN"))
        assertEquals(47, ActivityTypeStore.parse("sport:47"))
        assertEquals(200, ActivityTypeStore.parse("sport:200")) // unknown future code kept
    }

    @Test fun catalogHasAll83FitSportsAndOnlyTechnicalCodesAreNotSelectable() {
        assertEquals(83, SportCatalog.ALL_SPORTS.size)
        assertEquals(listOf(254, 255), SportCatalog.ALL_SPORTS.filterNot { it.selectable }.map { it.id })
        assertEquals("WALKING", SportCatalog.of(11)?.enumName)
        assertNull(SportCatalog.of(200))
    }
}

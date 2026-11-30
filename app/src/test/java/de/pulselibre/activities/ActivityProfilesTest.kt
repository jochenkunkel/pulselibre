package de.pulselibre.activities

import de.pulselibre.positiontracking.PositionPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

/** #809 F: acceptance cases on synthetic tracks (fix every 5 s, walking 1.4 m/s eastwards). */
class ActivityProfilesTest {
    private val t0 = 1_700_000_000_000L
    private fun walk(n: Int, acc: Float = 6f, alt: (Int) -> Double? = { 520.0 + it * 0.1 }, speed: (Int) -> Double = { 1.4 }, gapAt: Int = -1): List<PositionPoint> {
        var lon = 11.5; var time = t0
        return (0 until n).map { i ->
            if (i > 0) { val dt = if (i == gapAt) 300 else 5; time += dt * 1000L; lon += speed(i) * dt / (111_320 * 0.68) }
            PositionPoint(time, 48.1, lon, acc, "gps", alt(i))
        }
    }

    @Test fun goodOutdoorTrackHasBothProfiles() {
        val pts = walk(400) // 33 min, ~2.8 km, gentle 40 m climb
        val pace = ActivityProfiles.pace(pts)!!
        assertEquals(1000 / 1.4, pace.avgPaceSPerKm, 15.0)
        assertEquals(5.04, pace.averageSpeedKmh, 0.12)
        val el = ActivityProfiles.elevation(pts)!!
        assertEquals(40.0, el.ascentM.toDouble(), 6.0); assertTrue(el.descentM <= 4)
    }

    @Test fun speedPresentationPreservesStopsDistanceAndRuns() {
        val points = listOf(ActivityProfiles.Sample(1.0, 720.0, 0, 0.1),
            ActivityProfiles.Sample(2.0, ActivityProfiles.STOPPED, 0, 0.1),
            ActivityProfiles.Sample(3.0, 360.0, 1, 0.2))
        val p = ActivityProfiles.Pace(points, 720.0, 90, 180, 360.0)
        assertEquals(5.0, p.averageSpeedKmh, 0.0)
        assertEquals(10.0, p.bestSpeedKmh!!, 0.0)
        assertEquals(0.0, ActivityProfiles.speedKmh(ActivityProfiles.STOPPED), 0.0)
        val speeds = p.speedSamples()
        assertEquals(points[0].copy(y = 5.0), speeds[0])
        assertEquals(points[1], speeds[1])
        assertEquals(points[2].copy(y = 10.0), speeds[2])
    }

    @Test fun noGpsNoProfiles() { assertNull(ActivityProfiles.pace(emptyList())); assertNull(ActivityProfiles.elevation(emptyList())) }

    @Test fun networkPositionsUnlockNothing() {
        val pts = walk(400, acc = 120f)
        assertNull(ActivityProfiles.pace(pts)); assertNull(ActivityProfiles.elevation(pts))
    }

    @Test fun trackWithoutHeightShowsOnlyPace() {
        val pts = walk(400, alt = { null })
        assertNotNull(ActivityProfiles.pace(pts)); assertNull(ActivityProfiles.elevation(pts))
    }

    @Test fun jitteringHeightGivesNoInflatedAscent() {
        val pts = walk(400, alt = { 520.0 + 3 * sin(it * 1.7) })
        val el = ActivityProfiles.elevation(pts)
        assertTrue("ascent ${el?.ascentM}", el == null || el.ascentM < 15)
    }

    @Test fun gpsDropoutIsNotBridged() {
        // owner 29.11.: a GPS dropout is drawn as standing still (zero line), not bridged with a made-up pace
        val pace = ActivityProfiles.pace(walk(400, gapAt = 200))!!
        assertTrue(pace.samples.count { it.stopped } >= 2)
    }

    @Test fun standstillCountsToElapsedNotMoving() {
        val pace = ActivityProfiles.pace(walk(400, speed = { if (it in 150..250) 0.0 else 1.4 }))!!
        assertTrue("moving ${pace.movingS} elapsed ${pace.elapsedS}", pace.movingS < pace.elapsedS - 400)
    }

    @Test fun longActivityIsThinned() {
        assertTrue(ActivityProfiles.pace(walk(5000))!!.samples.size <= 420)
    }

    @Test fun climbFollowsExtremesSoNetMatchesStartToEnd() {
        // 610 down to 607, up to 613, down to 603: the 6 m climb from the low must count (before the fix: 0)
        val f = listOf(610.0, 608.0, 607.0, 609.0, 611.0, 613.0, 611.0, 607.0, 603.0)
        val (up, down) = ActivityProfiles.climb(f)
        assertEquals(6.0, up, 1e-9); assertEquals(10.0, down, 1e-9)
        // ascent - descent matches end - start within one dead band
        assertTrue(kotlin.math.abs((up - down) - (603.0 - 610.0)) < ActivityProfiles.ALT_HYSTERESIS_M)
    }
}

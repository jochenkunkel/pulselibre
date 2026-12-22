package de.pulselibre

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure sleep-stage analysis runs in wearable-core without Android, SQLite or app UI. */
class SleepStagesCoreTest {
    private val hour = 3_600_000L
    private val minute = 60_000L

    @Test fun segmentsMergeEqualNeighboursAndDropUnknownCodes() {
        val segments = SleepStages.segments(listOf(
            SleepStages.Event(0L, SleepStages.LIGHT),
            SleepStages.Event(30 * minute, SleepStages.LIGHT),
            SleepStages.Event(60 * minute, SleepStages.DEEP),
            SleepStages.Event(90 * minute, 9),
            SleepStages.Event(120 * minute, SleepStages.REM),
            SleepStages.Event(120 * minute, SleepStages.AWAKE)
        ))
        assertEquals(listOf(
            SleepStages.Segment(0L, 30 * minute, SleepStages.LIGHT),
            SleepStages.Segment(30 * minute, 60 * minute, SleepStages.DEEP),
            SleepStages.Segment(90 * minute, 120 * minute, SleepStages.AWAKE)
        ), segments)
    }

    @Test fun durationsAndFormattingKeepKnownStagesOnly() {
        val night = SleepStages.Night(listOf(
            SleepStages.Event(0L, SleepStages.LIGHT), SleepStages.Event(30 * minute, SleepStages.LIGHT),
            SleepStages.Event(60 * minute, SleepStages.DEEP), SleepStages.Event(90 * minute, SleepStages.AWAKE),
            SleepStages.Event(120 * minute, SleepStages.REM)
        ))
        val durations = SleepStages.durationsMs(night)
        assertEquals(30 * minute, durations[SleepStages.LIGHT])
        assertEquals(30 * minute, durations[SleepStages.DEEP])
        assertEquals(30 * minute, durations[SleepStages.AWAKE])
        assertEquals(30 * minute, durations[SleepStages.REM])
        assertNull(durations[0])
        assertEquals("1,0 h", SleepStages.formatHours(60 * minute, java.util.Locale.GERMANY))
        assertEquals("–", SleepStages.formatHours(null, java.util.Locale.GERMANY))
    }

    @Test fun nightsSplitOnSilenceAndMapToCalendarDates() {
        val zone = ZoneId.of("Europe/Berlin")
        val all = SleepStages.Night(listOf(
            SleepStages.Event(0L, SleepStages.LIGHT), SleepStages.Event(hour, SleepStages.AWAKE),
            SleepStages.Event(20 * hour, SleepStages.LIGHT), SleepStages.Event(21 * hour, SleepStages.REM)
        ))
        val nights = SleepStages.nights(all)
        assertEquals(2, nights.size)
        assertEquals(listOf(20 * hour, 21 * hour), SleepStages.latestNight(all).events.map { it.atMs })
        assertEquals(listOf(20 * hour, 21 * hour), nights[1].events.map { it.atMs })
        val day = LocalDate.of(1970, 1, 1)
        assertEquals(1, SleepStages.indexForDay(nights, day, zone))
        assertEquals(-1, SleepStages.indexForDay(nights, day.minusDays(10), zone))
    }

    @Test fun typedPointsMapToNightAndReadPortUsesBoundedWindow() {
        val now = 123_456_789L
        var observed: SleepStageReadRequest? = null
        val port = SleepStageReadPort { request ->
            observed = request
            listOf(
                ProjectionPoint(now - 2_000L, 1.0, "profile_code"),
                ProjectionPoint(now - 1_000L, 3.0, "profile_code"),
                ProjectionPoint(now, 5.0, "profile_code"),
                ProjectionPoint(now + 1L, 2.0, "profile_code"),
                ProjectionPoint(now + 2L, 1.0, "percent")
            ).filter { it.measuredAtMs >= request.startInclusiveMs && it.measuredAtMs < request.endExclusiveMs }
        }
        val night = SleepStages.read(port, now)
        assertEquals(SleepStageReadRequest(now - SleepStages.WINDOW_MS, now + 1), observed)
        assertEquals(listOf(1, 3), night.events.map { it.code })
        assertNull(SleepStages.of(listOf(ProjectionPoint(1L, 2.5, "profile_code"))).firstMs)
    }
}

package de.pulselibre

import de.pulselibre.SleepStages.AWAKE
import de.pulselibre.SleepStages.DEEP
import de.pulselibre.SleepStages.Event
import de.pulselibre.SleepStages.LIGHT
import de.pulselibre.SleepStages.REM
import de.pulselibre.SleepStages.Segment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** A sleep stage report closes the interval since the previous report; the first report only opens the night. */
class SleepStageSegmentsTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private fun at(y: Int, m: Int, d: Int, h: Int, min: Int = 0) = ZonedDateTime.of(y, m, d, h, min, 0, 0, berlin).toInstant().toEpochMilli()

    @Test fun issueExampleGivesFourContinuousIntervals() {
        val e = listOf(Event(at(2026, 11, 27, 1), LIGHT), Event(at(2026, 11, 27, 2), DEEP), Event(at(2026, 11, 27, 3), REM),
            Event(at(2026, 11, 27, 3, 15), AWAKE), Event(at(2026, 11, 27, 4), 0))
        assertEquals(listOf(
            Segment(at(2026, 11, 27, 1), at(2026, 11, 27, 2), DEEP), Segment(at(2026, 11, 27, 2), at(2026, 11, 27, 3), REM),
            Segment(at(2026, 11, 27, 3), at(2026, 11, 27, 3, 15), AWAKE)),
            SleepStages.segments(e))
    }

    @Test fun firstReportOnlyOpensAndSingleOrEmptyNightsGiveNothing() {
        assertTrue(SleepStages.segments(emptyList()).isEmpty())
        assertTrue(SleepStages.segments(listOf(Event(1_000, LIGHT))).isEmpty())
        val s = SleepStages.segments(listOf(Event(0, LIGHT), Event(60_000, DEEP)))
        assertEquals(listOf(Segment(0, 60_000, DEEP)), s)   // LIGHT has no reported start: not drawn
    }

    @Test fun unknownStagesStayGapsButLongReportedStagesArePreserved() {
        val h = 3_600_000L
        val s = SleepStages.segments(listOf(Event(0, LIGHT), Event(h, 0), Event(2 * h, 9), Event(3 * h, DEEP), Event(6 * h, REM), Event(7 * h, AWAKE)))
        assertEquals(listOf(Segment(2 * h, 3 * h, DEEP), Segment(3 * h, 6 * h, REM), Segment(6 * h, 7 * h, AWAKE)), s)
    }

    @Test fun twoHoursEightMinutesOfDeepSleepIsNotDiscarded() {
        val start = at(2026, 12, 3, 2, 12)
        val end = at(2026, 12, 3, 4, 20)
        assertEquals(listOf(Segment(start, end, DEEP)), SleepStages.segments(listOf(Event(start, LIGHT), Event(end, DEEP))))
    }

    @Test fun duplicateTimestampsKeepTheLaterReportAndEqualNeighboursMerge() {
        val s = SleepStages.segments(listOf(Event(0, LIGHT), Event(0, DEEP), Event(60_000, DEEP), Event(120_000, LIGHT), Event(180_000, AWAKE)))
        assertEquals(listOf(Segment(0, 60_000, DEEP), Segment(60_000, 120_000, LIGHT), Segment(120_000, 180_000, AWAKE)), s)
    }

    /** Synthetic night: short awake and REM reports must stay short, not stretch to the next report. */
    @Test fun shortStagesStayShortBetweenLongOnes() {
        val m = 60_000L
        val reports = listOf(Event(0, LIGHT), Event(40 * m, DEEP), Event(100 * m, LIGHT), Event(110 * m, AWAKE),
            Event(170 * m, LIGHT), Event(185 * m, REM), Event(245 * m, LIGHT))
        val s = SleepStages.segments(reports)
        assertEquals(Segment(0, 40 * m, DEEP), s.first())
        assertEquals(Segment(100 * m, 110 * m, AWAKE), s.single { it.code == AWAKE })
        assertEquals(Segment(170 * m, 185 * m, REM), s.single { it.code == REM })
    }

    @Test fun nightOverMidnightShowsBothDates() {
        val n = SleepStages.Night(listOf(Event(at(2026, 11, 26, 23, 10), LIGHT), Event(at(2026, 11, 27, 6, 40), AWAKE)))
        assertEquals(LocalDate.of(2026, 11, 26) to LocalDate.of(2026, 11, 27), SleepStages.dates(n, berlin))
        // the same instants seen from UTC-10 fall on one day
        val (a, b) = SleepStages.dates(n, ZoneId.of("Pacific/Honolulu"))!!
        assertEquals(a, b)
        assertNull(SleepStages.dates(SleepStages.Night(emptyList()), berlin))
        // first report after midnight: still the night from the previous evening
        val late = SleepStages.Night(listOf(Event(at(2026, 11, 27, 0, 57), LIGHT), Event(at(2026, 11, 27, 6, 37), REM)))
        assertEquals(LocalDate.of(2026, 11, 26) to LocalDate.of(2026, 11, 27), SleepStages.dates(late, berlin))
        // a nap in the afternoon stays one day
        val nap = SleepStages.Night(listOf(Event(at(2026, 11, 27, 14, 0), LIGHT), Event(at(2026, 11, 27, 15, 0), AWAKE)))
        assertEquals(LocalDate.of(2026, 11, 27) to LocalDate.of(2026, 11, 27), SleepStages.dates(nap, berlin))
    }

    @Test fun dstNightKeepsTrueDurations() {
        // 25.10.2026 02:00-03:00 occurs twice in Berlin; intervals use instants, so the night is 1 h longer
        val start = at(2026, 10, 25, 0); val end = at(2026, 10, 25, 4)
        val s = SleepStages.segments(listOf(Event(start, AWAKE), Event(end, LIGHT)))
        assertEquals(5 * 3_600_000L, s.single().endMs - s.single().startMs)
    }

    @Test fun latestNightIsTheBlockAfterTheLastLongSilence() {
        val h = 3_600_000L
        val all = SleepStages.Night(listOf(Event(0, LIGHT), Event(h, AWAKE), Event(20 * h, LIGHT), Event(21 * h, DEEP)))
        assertEquals(listOf(20 * h, 21 * h), SleepStages.latestNight(all).events.map { it.atMs })
    }
}

class SleepNightsTest {
    @Test fun nightsSplitAtLongSilencesOldestFirst() {
        val h = 3_600_000L
        val all = SleepStages.Night(listOf(SleepStages.Event(0, 2), SleepStages.Event(h, 1), SleepStages.Event(24 * h, 2),
            SleepStages.Event(25 * h, 3), SleepStages.Event(48 * h, 4)))
        val n = SleepStages.nights(all)
        org.junit.Assert.assertEquals(listOf(listOf(0L, h), listOf(24 * h, 25 * h), listOf(48 * h)), n.map { x -> x.events.map { it.atMs } })
        org.junit.Assert.assertTrue(SleepStages.nights(SleepStages.Night(emptyList())).isEmpty())
    }

    @Test fun pickedDayIsTheMorningOfTheNight() {
        val z = java.time.ZoneId.of("Europe/Berlin")
        fun at(d: Int, h: Int, m: Int = 0) = java.time.ZonedDateTime.of(2026, 11, d, h, m, 0, 0, z).toInstant().toEpochMilli()
        val n1 = SleepStages.Night(listOf(SleepStages.Event(at(27, 0, 57), 2), SleepStages.Event(at(27, 6, 37), 4)))
        val n2 = SleepStages.Night(listOf(SleepStages.Event(at(27, 23, 16), 2), SleepStages.Event(at(28, 7, 28), 1)))
        val nights = listOf(n1, n2)
        org.junit.Assert.assertEquals(0, SleepStages.indexForDay(nights, java.time.LocalDate.of(2026, 11, 27), z))
        org.junit.Assert.assertEquals(1, SleepStages.indexForDay(nights, java.time.LocalDate.of(2026, 11, 28), z))
        org.junit.Assert.assertEquals(0, SleepStages.indexForDay(nights, java.time.LocalDate.of(2026, 11, 26), z))
        org.junit.Assert.assertEquals(-1, SleepStages.indexForDay(nights, java.time.LocalDate.of(2026, 11, 20), z))
    }

    @Test fun durationsSumEachStageAndFormatWithOneDecimal() {
        val m = 60_000L
        val night = SleepStages.Night(listOf(
            SleepStages.Event(0, SleepStages.LIGHT), SleepStages.Event(30 * m, SleepStages.LIGHT),
            SleepStages.Event(48 * m, SleepStages.DEEP), SleepStages.Event(90 * m, SleepStages.LIGHT),
            SleepStages.Event(96 * m, SleepStages.AWAKE), SleepStages.Event(100 * m, 0)))
        val d = SleepStages.durationsMs(night)
        assertEquals(72 * m, d[SleepStages.LIGHT]); assertEquals(18 * m, d[SleepStages.DEEP])
        assertEquals(6 * m, d[SleepStages.AWAKE]); assertEquals(null, d[SleepStages.REM])
        assertEquals("0,3 h", SleepStages.formatHours(18 * m, java.util.Locale.GERMANY))
        assertEquals("1.2 h", SleepStages.formatHours(72 * m, java.util.Locale.US))
        assertEquals("–", SleepStages.formatHours(null, java.util.Locale.GERMANY))
        assertEquals(emptyMap<Int, Long>(), SleepStages.durationsMs(SleepStages.Night(emptyList())))
    }
}

package de.pulselibre

import de.pulselibre.BandSleepAssessment.Field
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #1016: synthetic records only; no real night is used. */
class BandSleepAssessmentTest {
    private fun le(v: Long, size: Int) = ByteArray(size) { i -> ((v shr (8 * i)) and 0xFF).toByte() }
    private fun u8(rec: Int, msg: Int, f: Int, v: Int) = Field(rec, msg, f, 0x02, le(v.toLong(), 1), false)
    private fun u16(rec: Int, msg: Int, f: Int, v: Int) = Field(rec, msg, f, 0x84, le(v.toLong(), 2), false)
    private fun u32(rec: Int, msg: Int, f: Int, v: Long) = Field(rec, msg, f, 0x86, le(v, 4), false)

    private val fitStart = 1_100_000_000L
    private fun window(rec: Int = 1, start: Long = fitStart, end: Long = fitStart + 7 * 3600) =
        listOf(u32(rec, 521, 3, start), u32(rec, 521, 5, end), u8(rec, 521, 1, 66),
            Field(rec, 521, 8, 0x84, le(999, 2), false))

    private fun assessment(rec: Int = 2) = listOf(
        u8(rec, 346, 6, 81), u8(rec, 346, 7, 59), u8(rec, 346, 4, 95), u8(rec, 346, 3, 60),
        u8(rec, 346, 5, 89), u8(rec, 346, 9, 0xFF), u8(rec, 346, 0, 90), u8(rec, 346, 11, 3), u16(rec, 346, 15, 2_150))

    @Test fun decodesWindowScoresAndRestlessMoments() {
        val n = BandSleepAssessment.decode(window() + assessment() + u8(3, 382, 1, 12))!!
        assertEquals((fitStart + 631_065_600L) * 1000L, n.startMs)
        assertEquals(7 * 3_600_000L, n.endMs - n.startMs)
        assertEquals(81, n.score); assertEquals(59, n.quality); assertEquals(95, n.durationScore)
        assertEquals(60, n.deepScore); assertEquals(89, n.lightScore); assertNull(n.remScore)
        assertEquals(90, n.awakeScore); assertEquals(3, n.awakenings); assertEquals(21.5, n.avgStress!!, 1e-9)
        assertEquals(12, n.restlessMoments)
    }

    @Test fun windowScoreIsUsedOnlyWithoutAssessment() {
        assertEquals(66, BandSleepAssessment.decode(window())!!.score)
    }

    @Test fun failsClosedOnMissingOrImplausibleWindow() {
        assertNull(BandSleepAssessment.decode(assessment()))
        assertNull(BandSleepAssessment.decode(window(end = fitStart)))
        assertNull(BandSleepAssessment.decode(window(end = fitStart + 21 * 3600)))
        assertNull(BandSleepAssessment.decode(window(1) + window(5)))
        assertNull(BandSleepAssessment.decode(window() + assessment(2) + assessment(4)))
    }

    @Test fun wrongBaseTypeIsTreatedAsMissing() {
        val bad = listOf(Field(2, 346, 6, 0x00, le(81, 1), false))
        assertEquals(66, BandSleepAssessment.decode(window() + bad)!!.score)
    }

    @Test fun bandsFollowTheVendorRanges() {
        assertEquals(BandSleepAssessment.Band.EXCELLENT, BandSleepAssessment.band(90))
        assertEquals(BandSleepAssessment.Band.GOOD, BandSleepAssessment.band(89))
        assertEquals(BandSleepAssessment.Band.GOOD, BandSleepAssessment.band(80))
        assertEquals(BandSleepAssessment.Band.FAIR, BandSleepAssessment.band(60))
        assertEquals(BandSleepAssessment.Band.POOR, BandSleepAssessment.band(59))
    }

    @Test fun nightIsMatchedByLargestOverlap() {
        val a = BandSleepAssessment.decode(window())!!
        val b = a.copy(startMs = a.endMs + 3_600_000L, endMs = a.endMs + 9 * 3_600_000L)
        assertEquals(a, BandSleepAssessment.forNight(listOf(a, b), a.startMs + 60_000L, a.endMs - 60_000L))
        assertNull(BandSleepAssessment.forNight(listOf(a), a.endMs + 1, a.endMs + 10))
    }
}

package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #875/#1050: synthetic values only. */
class HrvBandSummaryTest {
    private val now = 1_800_000_000_000L
    private fun r(m: String, t: Long, v: Double) = Triple(m, t, v)

    @Test fun newestRecordIsShownWithoutMixingRecords() {
        val old = now - 30 * 3_600_000L
        val new = now - 2 * 3_600_000L
        val s = HrvBandSummary.newest(listOf(
            r(HrvBandSummary.LAST_NIGHT, old, 40.0), r(HrvBandSummary.STATUS, old, 3.0),
            r(HrvBandSummary.BALANCED_LOWER, old, 30.0),
            r(HrvBandSummary.LAST_NIGHT, new, 50.0), r(HrvBandSummary.WEEKLY, new, 45.0),
            r(HrvBandSummary.STATUS, new, 4.0), r(HrvBandSummary.BALANCED_UPPER, new, 60.0)), now)!!
        assertEquals(new, s.measuredAtMs)
        assertEquals(50.0, s.lastNightMs!!, 0.0)
        assertEquals(HrvBandSummary.Status.BALANCED, s.status)
        assertNull(s.balancedLowerMs) // the older record's value is not borrowed
        assertNull(s.balancedRange)
    }

    @Test fun staleSummaryIsNotShown() {
        assertNull(HrvBandSummary.newest(listOf(r(HrvBandSummary.LAST_NIGHT, now - 40 * 3_600_000L, 50.0)), now))
    }

    @Test fun unknownStatusCodeStaysUnnamedAndRangeNeedsOrder() {
        val s = HrvBandSummary.newest(listOf(r(HrvBandSummary.STATUS, now, 9.0),
            r(HrvBandSummary.BALANCED_LOWER, now, 70.0), r(HrvBandSummary.BALANCED_UPPER, now, 60.0)), now)!!
        assertNull(s.status)
        assertEquals(9, s.statusCode)
        assertNull(s.balancedRange)
    }

    @Test fun baselineOnlyRecordIsNoSummary() {
        assertNull(HrvBandSummary.newest(listOf(r(HrvBandSummary.BALANCED_LOWER, now, 30.0)), now))
    }
}

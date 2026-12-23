package de.pulselibre

import de.pulselibre.TrendAnalysis.Direction
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class TrendAnalysisTest {
    private val today = LocalDate.of(2026, 11, 18)
    private fun series(from: Int, to: Int, value: (Int) -> Double?) =
        (from..to).mapNotNull { d -> value(d)?.let { today.minusDays(d.toLong()) to it } }.toMap()

    @Test fun noDataIsUnknownNotStable() {
        val r = TrendAnalysis.analyze(emptyMap(), today, 7, 1.0)
        assertEquals(Direction.UNKNOWN, r.direction); assertNull(r.delta); assertEquals(0, r.current.validDays)
    }
    @Test fun singleDayIsInsufficient() {
        val r = TrendAnalysis.analyze(mapOf(today.minusDays(1) to 60.0), today, 7, 1.0)
        assertEquals(Direction.UNKNOWN, r.direction); assertTrue(r.reason.contains("mindestens 4"))
    }
    @Test fun missingBaselineIsReportedSeparately() {
        val r = TrendAnalysis.analyze(series(1, 7) { 60.0 }, today, 7, 1.0)
        assertEquals(Direction.UNKNOWN, r.direction); assertTrue(r.reason.startsWith("Vergleichszeitraum"))
    }
    @Test fun clearDecreaseIsDownWithDelta() {
        val v = series(1, 14) { if (it <= 7) 56.0 else 62.0 }
        val r = TrendAnalysis.analyze(v, today, 7, 1.0)
        assertEquals(Direction.DOWN, r.direction); assertEquals(-6.0, r.delta!!, 1e-9)
    }
    @Test fun smallDifferenceBelowFloorIsStable() {
        val v = series(1, 14) { if (it <= 7) 60.5 else 60.0 }
        assertEquals(Direction.STABLE, TrendAnalysis.analyze(v, today, 7, 1.0).direction)
    }
    @Test fun medianIgnoresSingleOutlier() {
        val v = series(1, 14) { if (it == 3) 150.0 else if (it <= 7) 60.0 else 60.0 }
        val r = TrendAnalysis.analyze(v, today, 7, 1.0)
        assertEquals(60.0, r.current.median!!, 1e-9); assertEquals(Direction.STABLE, r.direction)
    }
    @Test fun gapsAreCountedAndMinimumDaysEnforced() {
        val v = series(1, 14) { if (it <= 7 && it % 2 == 0) null else 60.0 } // 4 valid of 7 in current
        val r = TrendAnalysis.analyze(v, today, 7, 1.0)
        assertEquals(4, r.current.validDays); assertEquals(3, r.current.missingDays)
        assertNotEquals(Direction.UNKNOWN, r.direction)
        val fewer = series(1, 14) { if (it <= 7 && it > 3) null else 60.0 } // 3 valid
        assertEquals(Direction.UNKNOWN, TrendAnalysis.analyze(fewer, today, 7, 1.0).direction)
    }
    @Test fun todayIsExcludedAndNonFiniteIgnored() {
        val v = series(1, 14) { 60.0 } + (today to 200.0) + (today.minusDays(2) to Double.NaN)
        val r = TrendAnalysis.analyze(v, today, 7, 1.0)
        assertEquals(6, r.current.validDays); assertEquals(60.0, r.current.median!!, 1e-9)
    }
    @Test fun minimumDaysScaleWithWindow() {
        assertEquals(4, TrendAnalysis.minValidDays(7)); assertEquals(14, TrendAnalysis.minValidDays(28))
        assertEquals(45, TrendAnalysis.minValidDays(90))
    }
    @Test fun medianSortsOddAndAveragesEvenSamples() {
        assertEquals(2.0, TrendAnalysis.median(listOf(3.0, 1.0, 2.0)), 0.0)
        assertEquals(2.5, TrendAnalysis.median(listOf(4.0, 1.0, 3.0, 2.0)), 0.0)
    }
}

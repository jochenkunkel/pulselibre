package de.pulselibre

import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Production Option-B cache/UI guard tests (generation + sequence + key scope). */
class TrendCacheProductionGenerationTest {
    private val day = LocalDate.of(2026, 12, 23)

    private fun data(today: LocalDate = day, step: Double = 500.0): TrendCardView.Data {
        val empty = emptyMap<LocalDate, Double>()
        val rest = TrendAnalysis.analyze(empty, today, 7, 1.0)
        val steps = TrendAnalysis.analyze(empty, today, 7, step)
        return TrendCardView.Data(
            FitnessOverview.assess(steps, rest), listOf(rest), listOf(steps),
            PairedCorrelation.analyze(empty, empty, 1), emptyList(), today = today
        )
    }

    @After fun clean() = TrendCache.invalidate()

    @Test fun refreshBeforeInvalidationCanDeliverUntilSuccessfulCommit() {
        val token = TrendCache.beginRefresh()
        val result = data()
        assertSame(result, TrendCache.acceptIfCurrent(token, result, "device:alpha"))
        assertSame(result, TrendCache.fresh(today = day, key = "device:alpha"))
        TrendCache.invalidateAfterSuccessfulCommit()
        assertFalse(TrendCache.isCurrent(token))
        assertNull(TrendCache.fresh(today = day, key = "device:alpha"))
        assertNull("invalidated token cannot reach UI", TrendCache.acceptIfCurrent(token, result, "device:alpha"))
    }

    @Test fun invalidationDuringRefreshDiscardsBothLateResultAndUiDelivery() {
        val token = TrendCache.beginRefresh()
        TrendCache.invalidateAfterSuccessfulCommit()
        val stale = data(step = 100.0)
        assertFalse(TrendCache.storeIfCurrent(token, stale, "device:alpha"))
        assertNull(TrendCache.acceptIfCurrent(token, stale, "device:alpha"))
        assertNull(TrendCache.fresh(today = day, key = "device:alpha"))
        val freshToken = TrendCache.beginRefresh()
        val fresh = data(step = 900.0)
        assertSame(fresh, TrendCache.acceptIfCurrent(freshToken, fresh, "device:alpha"))
        assertSame(fresh, TrendCache.fresh(today = day, key = "device:alpha"))
    }

    @Test fun concurrentRefreshesOnlyNewestSequenceIsAcceptedAndOlderCannotReachUi() {
        val old = TrendCache.beginRefresh()
        val new = TrendCache.beginRefresh()
        val oldResult = data(step = 100.0)
        val newResult = data(step = 200.0)
        assertTrue(TrendCache.storeIfCurrent(new, newResult, "device:alpha"))
        assertFalse("late older refresh must not overwrite newer cache", TrendCache.storeIfCurrent(old, oldResult, "device:alpha"))
        assertNull("older refresh must not be delivered to UI", TrendCache.acceptIfCurrent(old, oldResult, "device:alpha"))
        assertSame(newResult, TrendCache.acceptIfCurrent(new, newResult, "device:alpha"))
        assertSame(newResult, TrendCache.fresh(today = day, key = "device:alpha"))
    }

    @Test fun multipleSuccessfulCommitsAndRollbackDistinction() {
        val token = TrendCache.beginRefresh()
        TrendCache.acceptIfCurrent(token, data(step = 1.0), "device:alpha")
        TrendCache.invalidateAfterSuccessfulCommit()
        TrendCache.invalidateAfterSuccessfulCommit()
        assertNull(TrendCache.fresh(today = day, key = "device:alpha"))
        // A rollback/failed transaction simply does not call invalidateAfterSuccessfulCommit; nothing here changes.
        val current = TrendCache.beginRefresh()
        val valid = data(step = 2.0)
        assertSame(valid, TrendCache.acceptIfCurrent(current, valid, "device:alpha"))
        assertSame(valid, TrendCache.fresh(today = day, key = "device:alpha"))
        assertFalse(TrendCache.storeIfCurrent(token, data(step = 3.0), "device:alpha"))
        // Restore/reset call the same targeted invalidation.
        TrendCache.invalidate()
        assertNull(TrendCache.fresh(today = day, key = "device:alpha"))
    }

    @Test fun cacheKeyIsolationPreventsCrossDeviceAndDayLeaks() {
        val alpha = TrendCache.beginRefresh()
        val alphaData = data(step = 10.0)
        assertSame(alphaData, TrendCache.acceptIfCurrent(alpha, alphaData, "device:alpha"))
        assertNull(TrendCache.fresh(today = day, key = "device:beta"))
        assertNull(TrendCache.fresh(today = day.plusDays(1), key = "device:alpha"))
        val beta = TrendCache.beginRefresh()
        val betaData = data(step = 20.0)
        assertSame(betaData, TrendCache.acceptIfCurrent(beta, betaData, "device:beta"))
        assertNull("alpha entry was replaced by beta key", TrendCache.fresh(today = day, key = "device:alpha"))
        assertSame(betaData, TrendCache.fresh(today = day, key = "device:beta"))
        assertNotNull(TrendCache.fresh(now = System.currentTimeMillis(), today = day, key = "device:beta"))
    }
}

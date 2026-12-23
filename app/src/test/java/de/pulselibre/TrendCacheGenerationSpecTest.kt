package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test-only deterministic specification for owner decision S5 (Option B): a generation token must guard BOTH the
 * cache re-insertion and the delivery of an in-flight refresh to the UI. No production class is changed or wired
 * here; these tests define the acceptance behavior to implement only after explicit owner approval.
 */
class TrendCacheGenerationSpecTest {
    private class ProposedGate {
        var generation: Long = 0L
            private set
        var cached: String? = null
            private set
        var cachedGeneration: Long = -1L
            private set
        var cachedKeyDay: String? = null
            private set

        fun beginRefresh(): Long = generation

        fun successfulCommit(day: String = "2026-12-23") {
            generation++
            cached = null
            cachedGeneration = -1L
            cachedKeyDay = null
        }

        fun storeIfCurrent(token: Long, result: String, day: String): Boolean {
            if (token != generation) return false
            cached = result
            cachedGeneration = generation
            cachedKeyDay = day
            return true
        }

        /** The UI path must reject a result whose refresh token belongs to an invalidated generation. */
        fun deliverToUiIfCurrent(token: Long, result: String, currentDay: String): String? =
            if (token == generation && cached == result) result else null

        fun fresh(today: String): String? = cached.takeIf { cachedKeyDay == today }
    }

    @Test fun refreshBeforeInvalidationCanDeliverOnlyUntilCommitInvalidatesIt() {
        val gate = ProposedGate()
        val token = gate.beginRefresh()
        assertTrue(gate.storeIfCurrent(token, "old", "2026-12-23"))
        assertEquals("old", gate.deliverToUiIfCurrent(token, "old", "2026-12-23"))
        gate.successfulCommit()
        assertNull("invalidated cache is cleared", gate.fresh("2026-12-23"))
        assertNull("old result must not be delivered after invalidation", gate.deliverToUiIfCurrent(token, "old", "2026-12-23"))
    }

    @Test fun invalidationDuringRefreshDiscardsBothCacheAndUiDelivery() {
        val gate = ProposedGate()
        val token = gate.beginRefresh()
        gate.successfulCommit() // commit occurs while the refresh is in flight
        assertFalse("stale refresh must not re-insert into cache", gate.storeIfCurrent(token, "stale", "2026-12-23"))
        assertNull(gate.fresh("2026-12-23"))
        assertNull("stale refresh must not reach UI", gate.deliverToUiIfCurrent(token, "stale", "2026-12-23"))
    }

    @Test fun refreshAfterInvalidationUsesNewGenerationAndIsAccepted() {
        val gate = ProposedGate()
        gate.successfulCommit()
        val token = gate.beginRefresh()
        assertTrue(gate.storeIfCurrent(token, "fresh", "2026-12-23"))
        assertEquals("fresh", gate.fresh("2026-12-23"))
        assertEquals("fresh", gate.deliverToUiIfCurrent(token, "fresh", "2026-12-23"))
    }

    @Test fun concurrentRefreshesOnlyLatestGenerationIsDeliverable() {
        val gate = ProposedGate()
        val first = gate.beginRefresh()
        val second = gate.beginRefresh()
        gate.successfulCommit()
        assertFalse(gate.storeIfCurrent(first, "a", "2026-12-23"))
        assertTrue(gate.storeIfCurrent(second, "b", "2026-12-23"))
        assertEquals("b", gate.fresh("2026-12-23"))
        assertNull(gate.deliverToUiIfCurrent(first, "a", "2026-12-23"))
        assertEquals("b", gate.deliverToUiIfCurrent(second, "b", "2026-12-23"))
    }

    @Test fun rollbackFailedAggregationAndRestoreResetSequencesAreDeterministic() {
        val gate = ProposedGate()
        val token = gate.beginRefresh()
        gate.successfulCommit()
        gate.successfulCommit() // multiple successful commits invalidate each time
        assertFalse(gate.storeIfCurrent(token, "old", "2026-12-23"))
        // rollback / failed aggregation must not invalidate (no successfulCommit call)
        val current = gate.beginRefresh()
        assertTrue(gate.storeIfCurrent(current, "valid", "2026-12-23"))
        assertEquals("valid", gate.fresh("2026-12-23"))
        // restore/reset are successful data replacements -> invalidate like a commit
        gate.successfulCommit()
        assertNull(gate.fresh("2026-12-23"))
        assertFalse(gate.storeIfCurrent(current, "valid", "2026-12-23"))
    }

    @Test fun cacheKeyIsolationByCalendarDayAndGeneration() {
        val gate = ProposedGate()
        val token = gate.beginRefresh()
        assertTrue(gate.storeIfCurrent(token, "day-a", "2026-12-23"))
        assertEquals("day-a", gate.fresh("2026-12-23"))
        assertNull("different calendar day cannot reuse the slot", gate.fresh("2026-12-24"))
        gate.successfulCommit("2026-12-24")
        assertNull(gate.fresh("2026-12-23"))
        assertNull(gate.fresh("2026-12-24"))
        assertFalse(gate.storeIfCurrent(token, "old-day-a", "2026-12-23"))
    }
}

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
    private data class Token(val generation: Long, val sequence: Long)

    private class ProposedGate {
        var generation: Long = 0L
            private set
        private var nextSequence: Long = 0L
        private var storedSequence: Long = -1L
        var cached: String? = null
            private set
        var cachedKeyDay: String? = null
            private set

        fun beginRefresh(): Token {
            nextSequence++
            return Token(generation, nextSequence)
        }

        fun successfulCommit() {
            generation++
            cached = null
            cachedKeyDay = null
            storedSequence = -1L
        }

        fun storeIfCurrent(token: Token, result: String, day: String): Boolean {
            if (token.generation != generation) return false
            if (token.sequence <= storedSequence) return false
            storedSequence = token.sequence
            cached = result
            cachedKeyDay = day
            return true
        }

        /** The UI path must reject a result whose refresh token was invalidated or superseded. */
        fun deliverToUiIfCurrent(token: Token, result: String): String? =
            if (token.generation == generation && token.sequence == storedSequence && cached == result) result else null

        fun fresh(today: String): String? = cached.takeIf { cachedKeyDay == today }
    }

    @Test fun refreshBeforeInvalidationCanDeliverOnlyUntilCommitInvalidatesIt() {
        val gate = ProposedGate()
        val token = gate.beginRefresh()
        assertTrue(gate.storeIfCurrent(token, "old", "2026-12-23"))
        assertEquals("old", gate.deliverToUiIfCurrent(token, "old"))
        gate.successfulCommit()
        assertNull("invalidated cache is cleared", gate.fresh("2026-12-23"))
        assertNull("old result must not be delivered after invalidation", gate.deliverToUiIfCurrent(token, "old"))
    }

    @Test fun invalidationDuringRefreshDiscardsBothCacheAndUiDelivery() {
        val gate = ProposedGate()
        val token = gate.beginRefresh()
        gate.successfulCommit() // commit occurs while the refresh is in flight
        assertFalse("stale refresh must not re-insert into cache", gate.storeIfCurrent(token, "stale", "2026-12-23"))
        assertNull(gate.fresh("2026-12-23"))
        assertNull("stale refresh must not reach UI", gate.deliverToUiIfCurrent(token, "stale"))
    }

    @Test fun refreshAfterInvalidationUsesNewGenerationAndIsAccepted() {
        val gate = ProposedGate()
        gate.successfulCommit()
        val token = gate.beginRefresh()
        assertTrue(gate.storeIfCurrent(token, "fresh", "2026-12-23"))
        assertEquals("fresh", gate.fresh("2026-12-23"))
        assertEquals("fresh", gate.deliverToUiIfCurrent(token, "fresh"))
    }

    @Test fun concurrentRefreshesOnlyLatestAcceptedResultIsDeliverable() {
        val gate = ProposedGate()
        val older = gate.beginRefresh()
        val newer = gate.beginRefresh()
        // The newer refresh finishes first and is stored; the older finishing later must be rejected.
        assertTrue(gate.storeIfCurrent(newer, "newer", "2026-12-23"))
        assertFalse("older concurrent result must not overwrite newer", gate.storeIfCurrent(older, "older", "2026-12-23"))
        assertEquals("newer", gate.fresh("2026-12-23"))
        assertNull("older concurrent result must not reach UI", gate.deliverToUiIfCurrent(older, "older"))
        assertEquals("newer", gate.deliverToUiIfCurrent(newer, "newer"))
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
        assertNull(gate.deliverToUiIfCurrent(current, "valid"))
    }

    @Test fun cacheKeyIsolationByCalendarDayAndGeneration() {
        val gate = ProposedGate()
        val token = gate.beginRefresh()
        assertTrue(gate.storeIfCurrent(token, "day-a", "2026-12-23"))
        assertEquals("day-a", gate.fresh("2026-12-23"))
        assertNull("different calendar day cannot reuse the slot", gate.fresh("2026-12-24"))
        gate.successfulCommit()
        assertNull(gate.fresh("2026-12-23"))
        assertNull(gate.fresh("2026-12-24"))
        assertFalse(gate.storeIfCurrent(token, "old-day-a", "2026-12-23"))
    }
}

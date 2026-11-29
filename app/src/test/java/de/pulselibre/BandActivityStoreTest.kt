package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BandActivityStoreTest {
    @Test fun reportValues() {
        assertEquals(3, BandActivityStore.fromReport("battery=60%,bandActivity=3,activityEnd=no,"))
        assertEquals(BandActivityStore.NONE, BandActivityStore.fromReport("x,bandActivity=subscribed,y"))
        assertNull(BandActivityStore.fromReport("x,bandActivity=none,y"))
        assertNull(BandActivityStore.fromReport("no field"))
    }

    @Test fun activeOnlyForUnfinishedAndFreshStates() {
        val now = 10_000_000_000L
        assertTrue(BandActivityStore.isActive(3, now - 60_000, now))
        assertTrue(BandActivityStore.isActive(1, now, now))
        assertTrue(BandActivityStore.isActive(5, now, now))
        assertTrue(BandActivityStore.isActive(9, now, now)) // walk activity, S10 28.11.2026
        assertFalse(BandActivityStore.isActive(4, now, now))
        assertFalse(BandActivityStore.isActive(BandActivityStore.NONE, now, now))
        assertFalse(BandActivityStore.isActive(null, now, now))
        assertFalse(BandActivityStore.isActive(3, now - BandActivityStore.MAX_AGE_MS - 1, now))
    }

    @Test fun savedActivityIsStoredAsFinished() {
        assertEquals(BandActivityStore.READY, BandActivityStore.codeToStore("bandActivity=5,activityEnd=save-sent,"))
        assertEquals(1, BandActivityStore.codeToStore("bandActivity=1,activityEnd=stop-sent,"))
        assertNull(BandActivityStore.codeToStore("bandActivity=none,activityEnd=no,"))
    }

    @Test fun liveRecorderShortensTheAgeOfARunningState() {
        // S10 29.11.2026: with the recorder re-confirming every 10 min, a 'running' older than 20 min is stale
        val now = 10_000_000_000L
        assertTrue(BandActivityStore.isActive(3, now - 19 * 60_000L, now) && 19 * 60_000L <= BandActivityStore.LIVE_MAX_AGE_MS)
        assertTrue(25 * 60_000L > BandActivityStore.LIVE_MAX_AGE_MS)
    }
}

package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupSessionWaitTest {
    private var now = 0L
    private val sleep: (Long) -> Unit = { now += it }

    @Test fun acquiresImmediatelyWhenFree() {
        var calls = 0
        assertTrue(BackupSessionWait.acquire({ calls++; true }, { false }, { now }, sleep))
        assertEquals(1, calls); assertEquals(0L, now)
    }

    @Test fun waitsUntilTheRunningSessionEnds() {
        assertTrue(BackupSessionWait.acquire({ now >= 37_000L }, { false }, { now }, sleep))
        assertEquals(40_000L, now)
    }

    @Test fun givesUpAfterTheBoundedWait() {
        assertFalse(BackupSessionWait.acquire({ false }, { false }, { now }, sleep))
        assertEquals(BackupSessionWait.MAX_WAIT_MS, now)
    }

    @Test fun stopsWhenWorkManagerStopsTheWorker() {
        assertFalse(BackupSessionWait.acquire({ false }, { now >= 10_000L }, { now }, sleep))
        assertEquals(10_000L, now)
    }
}

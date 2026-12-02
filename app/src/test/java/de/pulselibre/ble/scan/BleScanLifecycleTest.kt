package de.pulselibre.ble.scan

import de.pulselibre.BleSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleScanLifecycleTest {
    @Test fun startIsSingleAndProducesCurrentTimeoutGeneration() {
        val lifecycle = BleScanLifecycle()
        val generation = lifecycle.begin()

        assertNotNull(generation)
        assertNull(lifecycle.begin())
        assertTrue(lifecycle.isScanning)
        assertEquals(BleSessionState.SCANNING, lifecycle.sessionState)
        assertTrue(lifecycle.shouldTimeout(requireNotNull(generation)))
    }

    @Test fun stopInvalidatesPendingTimeoutAndIsIdempotent() {
        val lifecycle = BleScanLifecycle()
        val generation = requireNotNull(lifecycle.begin())

        assertTrue(lifecycle.end())
        assertFalse(lifecycle.end())
        assertFalse(lifecycle.shouldTimeout(generation))
        assertFalse(lifecycle.acceptsResults())
        assertEquals(BleSessionState.IDLE, lifecycle.sessionState)
    }

    @Test fun failedScanRejectsResultsAndCanBeRestarted() {
        val lifecycle = BleScanLifecycle()
        val generation = requireNotNull(lifecycle.begin())
        lifecycle.fail()

        assertFalse(lifecycle.isScanning)
        assertFalse(lifecycle.acceptsResults())
        assertFalse(lifecycle.shouldTimeout(generation))
        assertEquals(BleSessionState.ERROR, lifecycle.sessionState)
        assertNotNull(lifecycle.begin())
        assertEquals(BleSessionState.SCANNING, lifecycle.sessionState)
    }

    @Test fun closeInvalidatesPendingWorkAndCannotRestart() {
        val lifecycle = BleScanLifecycle()
        val generation = requireNotNull(lifecycle.begin())

        assertTrue(lifecycle.close())
        assertFalse(lifecycle.close())
        assertFalse(lifecycle.shouldTimeout(generation))
        assertFalse(lifecycle.acceptsResults())
        assertNull(lifecycle.begin())
        assertEquals(BleSessionState.IDLE, lifecycle.sessionState)
    }
}

package de.pulselibre.wearable.android.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PassiveBleScanLifecycleTest {
    @Test fun startIsSingleAndProducesCurrentTimeoutGeneration() {
        val lifecycle = PassiveBleScanLifecycle()
        val generation = lifecycle.begin()

        assertNotNull(generation)
        assertNull(lifecycle.begin())
        assertTrue(lifecycle.isScanning)
        assertEquals(ScanState.SCANNING, lifecycle.state)
        assertTrue(lifecycle.shouldTimeout(requireNotNull(generation)))
    }

    @Test fun stopInvalidatesPendingTimeoutAndIsIdempotent() {
        val lifecycle = PassiveBleScanLifecycle()
        val generation = requireNotNull(lifecycle.begin())

        assertTrue(lifecycle.end())
        assertFalse(lifecycle.end())
        assertFalse(lifecycle.shouldTimeout(generation))
        assertFalse(lifecycle.acceptsResults())
        assertEquals(ScanState.IDLE, lifecycle.state)
    }

    @Test fun failedScanRejectsResultsAndCanBeRestarted() {
        val lifecycle = PassiveBleScanLifecycle()
        val generation = requireNotNull(lifecycle.begin())
        lifecycle.fail()

        assertFalse(lifecycle.isScanning)
        assertFalse(lifecycle.acceptsResults())
        assertFalse(lifecycle.shouldTimeout(generation))
        assertEquals(ScanState.ERROR, lifecycle.state)
        assertNotNull(lifecycle.begin())
        assertEquals(ScanState.SCANNING, lifecycle.state)
    }

    @Test fun closeInvalidatesPendingWorkAndCannotRestart() {
        val lifecycle = PassiveBleScanLifecycle()
        val generation = requireNotNull(lifecycle.begin())

        assertTrue(lifecycle.close())
        assertFalse(lifecycle.close())
        assertFalse(lifecycle.shouldTimeout(generation))
        assertFalse(lifecycle.acceptsResults())
        assertNull(lifecycle.begin())
        assertEquals(ScanState.IDLE, lifecycle.state)
    }
}

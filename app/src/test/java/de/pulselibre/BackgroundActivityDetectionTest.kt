package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminRealtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundActivityDetectionTest {
    @Test fun backgroundDetectionDefaultsToEnabled() {
        assertTrue(BackgroundActivityDetection.DEFAULT_ENABLED)
    }

    @Test fun visibleOverviewUsesConnectRealtimeEvenWhenBackgroundDetectionIsOff() {
        assertEquals(
            BackgroundActivityDetection.Mode.VISIBLE_REALTIME,
            BackgroundActivityDetection.mode(true, true, false, false)
        )
    }

    @Test fun backgroundUsesActivityWatcherByDefaultAndStopsWhenDisabled() {
        assertEquals(
            BackgroundActivityDetection.Mode.ACTIVITY_WATCH,
            BackgroundActivityDetection.mode(false, true, true, false)
        )
        assertEquals(
            BackgroundActivityDetection.Mode.STOPPED,
            BackgroundActivityDetection.mode(false, true, false, false)
        )
    }

    @Test fun deliberateFullRecordingRemainsActiveRegardlessOfVisibilityPreference() {
        assertEquals(
            BackgroundActivityDetection.Mode.FULL_RECORDING,
            BackgroundActivityDetection.mode(false, false, false, true)
        )
    }

    @Test fun systemRestartRestoresConfiguredWatcherWithoutResumingFullRecording() {
        assertTrue(BackgroundActivityDetection.shouldResumeWatcher(true, true, false))
        assertEquals(false, BackgroundActivityDetection.shouldResumeWatcher(false, true, false))
        assertEquals(false, BackgroundActivityDetection.shouldResumeWatcher(true, false, false))
        assertEquals(false, BackgroundActivityDetection.shouldResumeWatcher(true, true, true))
    }

    // #1052: the visible overview registers every decoded service, including RR (12), stress (13) and SpO₂ (19).
    @Test fun visibleRealtimeRegistersAllDecodedServices() {
        assertEquals(GarminRealtime.SUPPORTED_SERVICES, GarminRealtime.VISIBLE_SERVICES)
        assertTrue(GarminRealtime.VISIBLE_SERVICES.containsAll(listOf(12, 13, 19)))
        assertFalse(GarminRealtime.VISIBLE_SERVICES.any { it == 22 || it == 29 })
    }
}

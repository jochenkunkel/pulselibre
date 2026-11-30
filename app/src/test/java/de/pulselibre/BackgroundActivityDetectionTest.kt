package de.pulselibre

import org.junit.Assert.assertEquals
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

    @Test fun visibleRealtimeServicesMatchConnectAnalysis() {
        assertEquals(listOf(6, 7, 29, 10, 8, 21, 20, 22), GarminRealtime.CONNECT_VISIBLE_SERVICES)
    }
}

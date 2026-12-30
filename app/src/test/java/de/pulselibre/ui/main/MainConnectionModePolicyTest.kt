package de.pulselibre.ui.main

import de.pulselibre.ui.main.MainConnectionModePolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class MainConnectionModePolicyTest {
    @Test fun activeFullRecordingAndPendingSyncResumeKeepTheirCurrentOwner() {
        assertEquals(Action.NONE, decide(
            resumeAfterSync = true,
            appVisible = true,
            overviewSelected = true,
        ))
        assertEquals(Action.NONE, decide(
            recordingRunning = true,
            appVisible = false,
            backgroundDetectionEnabled = false,
        ))
    }

    @Test fun visibleOverviewRequestsRealtimeWhileOtherVisibleTabsKeepActivityWatch() {
        assertEquals(Action.VISIBLE_REALTIME, decide(appVisible = true, overviewSelected = true))
        assertEquals(Action.ACTIVITY_WATCH, decide(appVisible = true, overviewSelected = false))
    }

    @Test fun backgroundDetectionStartsWatcherAndDisabledDetectionStopsIt() {
        assertEquals(Action.ACTIVITY_WATCH, decide(
            appVisible = false,
            overviewSelected = false,
            backgroundDetectionEnabled = true,
        ))
        assertEquals(Action.STOP, decide(
            appVisible = false,
            overviewSelected = false,
            backgroundDetectionEnabled = false,
        ))
    }

    @Test fun aPendingStopDoesNotCountAsFullRecording() {
        assertEquals(Action.VISIBLE_REALTIME, decide(
            appVisible = true,
            overviewSelected = true,
            recordingRunning = true,
            stopRequested = true,
        ))
    }

    @Test fun staleRunningFlagOfAKilledServiceDoesNotBlockReconnect() {
        // #1049: Android ended the service in the background; the stored flag still says "running".
        assertEquals(Action.VISIBLE_REALTIME, decide(
            appVisible = true,
            overviewSelected = true,
            recordingRunning = true,
            serviceAlive = false,
        ))
        assertEquals(Action.NONE, decide(
            appVisible = true,
            overviewSelected = true,
            recordingRunning = true,
            serviceAlive = true,
        ))
    }

    @Test fun requiredStorageRecoveryStopsModeRequestsInsteadOfStartingForegroundService() {
        assertEquals(Action.STOP, decide(
            appVisible = true,
            overviewSelected = true,
            storageRecoveryRequired = true,
        ))
        assertEquals(Action.STOP, decide(
            appVisible = false,
            backgroundDetectionEnabled = true,
            storageRecoveryRequired = true,
        ))
        assertEquals(Action.STOP, decide(
            recordingRunning = true,
            stopRequested = true,
            serviceAlive = false,
            storageRecoveryRequired = true,
        ))
    }

    private fun decide(
        appVisible: Boolean = false,
        overviewSelected: Boolean = false,
        backgroundDetectionEnabled: Boolean = true,
        resumeAfterSync: Boolean = false,
        recordingRunning: Boolean = false,
        stopRequested: Boolean = false,
        activityWatchRunning: Boolean = false,
        visibleRealtimeRunning: Boolean = false,
        serviceAlive: Boolean = true,
        storageRecoveryRequired: Boolean = false,
    ) = MainConnectionModePolicy.action(
        appVisible = appVisible,
        overviewSelected = overviewSelected,
        backgroundDetectionEnabled = backgroundDetectionEnabled,
        resumeAfterSync = resumeAfterSync,
        recordingRunning = recordingRunning,
        stopRequested = stopRequested,
        activityWatchRunning = activityWatchRunning,
        visibleRealtimeRunning = visibleRealtimeRunning,
        serviceAlive = serviceAlive,
        storageRecoveryRequired = storageRecoveryRequired,
    )
}

package de.pulselibre.wearable.core

import org.junit.Assert.assertEquals
import org.junit.Test

class WearableRetrievalPlannerTest {
    @Test fun visibleOverviewChoosesRealtimeRegardlessOfBackgroundWatchSetting() {
        assertEquals(
            WearableCollectionMode.VISIBLE_REALTIME,
            WearableRetrievalPlanner.collectionMode(
                appVisible = true,
                overviewSelected = true,
                backgroundDetectionEnabled = false,
                fullRecording = false,
            ),
        )
    }

    @Test fun otherVisibleTabsUseActivityWatch() {
        assertEquals(
            WearableCollectionMode.ACTIVITY_WATCH,
            WearableRetrievalPlanner.collectionMode(
                appVisible = true,
                overviewSelected = false,
                backgroundDetectionEnabled = false,
                fullRecording = false,
            ),
        )
    }

    @Test fun backgroundUsesWatcherOnlyWhenEnabled() {
        val enabled = WearableRetrievalPlanner.collectionMode(false, false, true, false)
        val disabled = WearableRetrievalPlanner.collectionMode(false, false, false, false)

        assertEquals(WearableCollectionMode.ACTIVITY_WATCH, enabled)
        assertEquals(WearableCollectionMode.STOPPED, disabled)
    }

    @Test fun fullRecordingAndSyncPauseKeepTheirExistingPrecedence() {
        val fullRecording = state(recordingRunning = true)
        val syncPause = state(recordingRunning = true, resumeAfterSync = true)

        assertEquals(WearableConnectionAction.NONE, WearableRetrievalPlanner.connectionAction(fullRecording))
        assertEquals(WearableConnectionAction.NONE, WearableRetrievalPlanner.connectionAction(syncPause))
    }

    @Test fun staleRecordingFlagDoesNotPreventStopWhenServiceIsDead() {
        assertEquals(
            WearableConnectionAction.STOP,
            WearableRetrievalPlanner.connectionAction(
                state(recordingRunning = true, serviceAlive = false, backgroundDetectionEnabled = false),
            ),
        )
    }

    @Test fun requiredStorageRecoveryBlocksAutomaticServiceStarts() {
        assertEquals(
            WearableConnectionAction.STOP,
            WearableRetrievalPlanner.connectionAction(
                state(appVisible = true, overviewSelected = true, storageRecoveryRequired = true),
            ),
        )
        assertEquals(
            WearableConnectionAction.STOP,
            WearableRetrievalPlanner.connectionAction(
                state(appVisible = false, backgroundDetectionEnabled = true, storageRecoveryRequired = true),
            ),
        )
        assertEquals(
            WearableConnectionAction.STOP,
            WearableRetrievalPlanner.connectionAction(
                state(recordingRunning = true, serviceAlive = false, storageRecoveryRequired = true),
            ),
        )
    }

    @Test fun existingVisibleAndWatcherModesArePreserved() {
        assertEquals(
            WearableConnectionAction.VISIBLE_REALTIME,
            WearableRetrievalPlanner.connectionAction(
                state(appVisible = true, overviewSelected = true, visibleRealtimeRunning = true),
            ),
        )
        assertEquals(
            WearableConnectionAction.ACTIVITY_WATCH,
            WearableRetrievalPlanner.connectionAction(
                state(appVisible = false, backgroundDetectionEnabled = true, activityWatchRunning = true),
            ),
        )
    }

    private fun state(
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
    ) = WearableLifecycleState(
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

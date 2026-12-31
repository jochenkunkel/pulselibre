package de.pulselibre.ui.main

import de.pulselibre.wearable.core.WearableConnectionAction
import de.pulselibre.wearable.core.WearableLifecycleState
import de.pulselibre.wearable.core.WearableRetrievalPlanner

/** Chooses the requested CIRQA connection mode; Android effects are applied by [MainConnectionModeController]. */
internal object MainConnectionModePolicy {
    enum class Action { NONE, STOP, VISIBLE_REALTIME, ACTIVITY_WATCH }

    fun action(
        appVisible: Boolean,
        overviewSelected: Boolean,
        backgroundDetectionEnabled: Boolean,
        resumeAfterSync: Boolean,
        recordingRunning: Boolean,
        stopRequested: Boolean,
        activityWatchRunning: Boolean,
        visibleRealtimeRunning: Boolean,
        serviceAlive: Boolean = true,
        storageRecoveryRequired: Boolean = false,
    ): Action {
        return when (WearableRetrievalPlanner.connectionAction(
            WearableLifecycleState(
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
        )) {
            WearableConnectionAction.NONE -> Action.NONE
            WearableConnectionAction.STOP -> Action.STOP
            WearableConnectionAction.VISIBLE_REALTIME -> Action.VISIBLE_REALTIME
            WearableConnectionAction.ACTIVITY_WATCH -> Action.ACTIVITY_WATCH
        }
    }
}

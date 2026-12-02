package de.pulselibre.ui.main

import de.pulselibre.BackgroundActivityDetection

/** Chooses the requested CIRQA connection mode; Android permissions and service commands stay with the host Activity. */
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
    ): Action {
        if (resumeAfterSync) return Action.NONE

        val fullRecording = recordingRunning && !stopRequested && !activityWatchRunning && !visibleRealtimeRunning
        if (fullRecording) return Action.NONE

        return when (BackgroundActivityDetection.mode(
            appVisible = appVisible,
            overviewSelected = overviewSelected,
            backgroundDetection = backgroundDetectionEnabled,
            fullRecording = fullRecording,
        )) {
            BackgroundActivityDetection.Mode.FULL_RECORDING -> Action.NONE
            BackgroundActivityDetection.Mode.VISIBLE_REALTIME -> Action.VISIBLE_REALTIME
            BackgroundActivityDetection.Mode.ACTIVITY_WATCH -> Action.ACTIVITY_WATCH
            BackgroundActivityDetection.Mode.STOPPED -> Action.STOP
        }
    }
}

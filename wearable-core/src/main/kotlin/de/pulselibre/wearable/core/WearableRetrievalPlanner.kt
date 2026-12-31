package de.pulselibre.wearable.core

/** Inputs from Android lifecycle/service state; this policy itself has no Android or vendor dependencies. */
data class WearableLifecycleState(
    val appVisible: Boolean,
    val overviewSelected: Boolean,
    val backgroundDetectionEnabled: Boolean,
    val resumeAfterSync: Boolean,
    val recordingRunning: Boolean,
    val stopRequested: Boolean,
    val activityWatchRunning: Boolean,
    val visibleRealtimeRunning: Boolean,
    val serviceAlive: Boolean = true,
    val storageRecoveryRequired: Boolean = false,
)

enum class WearableCollectionMode {
    FULL_RECORDING,
    VISIBLE_REALTIME,
    ACTIVITY_WATCH,
    STOPPED,
}

enum class WearableConnectionAction {
    NONE,
    STOP,
    VISIBLE_REALTIME,
    ACTIVITY_WATCH,
}

/**
 * Chooses the single collection mode for the current lifecycle snapshot. Device adapters translate that mode to
 * supported protocol operations. History sync and metadata reads are separate, explicit session operations.
 */
object WearableRetrievalPlanner {
    fun collectionMode(
        appVisible: Boolean,
        overviewSelected: Boolean,
        backgroundDetectionEnabled: Boolean,
        fullRecording: Boolean,
    ): WearableCollectionMode = when {
        fullRecording -> WearableCollectionMode.FULL_RECORDING
        appVisible && overviewSelected -> WearableCollectionMode.VISIBLE_REALTIME
        appVisible || backgroundDetectionEnabled -> WearableCollectionMode.ACTIVITY_WATCH
        else -> WearableCollectionMode.STOPPED
    }

    fun connectionAction(state: WearableLifecycleState): WearableConnectionAction {
        // A required storage recovery may only be cleared by an explicit user start, never by a
        // lifecycle/mode request. Returning STOP performs at most a stop of an already alive service
        // and never starts a foreground service that would immediately reject and stop again.
        if (state.storageRecoveryRequired) return WearableConnectionAction.STOP
        if (state.resumeAfterSync) return WearableConnectionAction.NONE

        // A persisted flag alone does not count: a killed service cannot own a live session.
        val fullRecording = state.recordingRunning && state.serviceAlive && !state.stopRequested &&
            !state.activityWatchRunning && !state.visibleRealtimeRunning
        if (fullRecording) return WearableConnectionAction.NONE

        return when (collectionMode(
            appVisible = state.appVisible,
            overviewSelected = state.overviewSelected,
            backgroundDetectionEnabled = state.backgroundDetectionEnabled,
            fullRecording = fullRecording,
        )) {
            WearableCollectionMode.FULL_RECORDING -> WearableConnectionAction.NONE
            WearableCollectionMode.VISIBLE_REALTIME -> WearableConnectionAction.VISIBLE_REALTIME
            WearableCollectionMode.ACTIVITY_WATCH -> WearableConnectionAction.ACTIVITY_WATCH
            WearableCollectionMode.STOPPED -> WearableConnectionAction.STOP
        }
    }
}

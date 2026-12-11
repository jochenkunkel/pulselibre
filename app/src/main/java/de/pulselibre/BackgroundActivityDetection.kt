package de.pulselibre

import android.content.Context
import androidx.core.content.edit
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableRetrievalPlanner

/** Preference and lifecycle policy for recognizing CIRQA activities while PulseLibre is not visible. */
object BackgroundActivityDetection {
    private const val STORE = "activity_detection"
    private const val KEY = "detect_when_app_not_visible"
    const val DEFAULT_ENABLED = true

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
            .getBoolean(KEY, DEFAULT_ENABLED)

    fun save(context: Context, enabled: Boolean) {
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit {
            putBoolean(KEY, enabled)
        }
    }

    enum class Mode { FULL_RECORDING, VISIBLE_REALTIME, ACTIVITY_WATCH, STOPPED }

    fun mode(appVisible: Boolean, overviewSelected: Boolean, backgroundDetection: Boolean,
             fullRecording: Boolean): Mode = when (WearableRetrievalPlanner.collectionMode(
        appVisible = appVisible,
        overviewSelected = overviewSelected,
        backgroundDetectionEnabled = backgroundDetection,
        fullRecording = fullRecording,
    )) {
        WearableCollectionMode.FULL_RECORDING -> Mode.FULL_RECORDING
        WearableCollectionMode.VISIBLE_REALTIME -> Mode.VISIBLE_REALTIME
        WearableCollectionMode.ACTIVITY_WATCH -> Mode.ACTIVITY_WATCH
        WearableCollectionMode.STOPPED -> Mode.STOPPED
    }

    fun shouldResumeWatcher(backgroundDetection: Boolean, serviceWasRunning: Boolean,
                            stopWasRequested: Boolean): Boolean =
        backgroundDetection && serviceWasRunning && !stopWasRequested
}

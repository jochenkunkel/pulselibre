package de.pulselibre

/** Enables the end/save action only for a currently confirmed activity and an idle sync path. */
internal object ActivityEndButtonPolicy {
    fun isEnabled(
        activityRunning: Boolean,
        endInProgress: Boolean,
        manualSync: Boolean,
        automaticSync: Boolean
    ): Boolean = activityRunning && !endInProgress && !manualSync && !automaticSync
}

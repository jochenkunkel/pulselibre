package de.pulselibre.positiontracking

/** Action needed to make phone GPS tracking match the band's current activity state. */
internal enum class PositionTrackFollowAction { NO_OP, REQUEST_LOCATION_PERMISSION, START, STOP }

/** Pure decision boundary for following band activity with a phone position track. */
internal object PositionTrackFollowPolicy {
    fun decide(
        trackingEnabled: Boolean,
        bandActivityActive: Boolean,
        trackRunning: Boolean,
        hasLocationPermission: Boolean
    ): PositionTrackFollowAction = when {
        !trackingEnabled && trackRunning -> PositionTrackFollowAction.STOP
        !trackingEnabled -> PositionTrackFollowAction.NO_OP
        bandActivityActive && !trackRunning && hasLocationPermission -> PositionTrackFollowAction.START
        bandActivityActive && !trackRunning -> PositionTrackFollowAction.REQUEST_LOCATION_PERMISSION
        !bandActivityActive && trackRunning -> PositionTrackFollowAction.STOP
        else -> PositionTrackFollowAction.NO_OP
    }
}

package de.pulselibre

import android.content.Context
import android.content.Intent
import de.pulselibre.positiontracking.PositionTracking
import de.pulselibre.positiontracking.PositionTrackingService

/**
 * #791: start/stop the position track when the recorder sees the band activity change, without the app being opened.
 * Android may refuse a location service started from the background; then the app catches up on its next resume.
 */
object PositionTrackFollow {
    fun follow(context: Context, active: Boolean) {
        if (ExplicitAppExit.isRequested(context)) return
        val tracking = PositionTracking.liveSession(context) != null
        // #803/1: with the option off, a running track is stopped, never started
        if (!PositionTracking.isEnabled(context)) {
            if (tracking) try {
                context.startService(Intent(context, PositionTrackingService::class.java).setAction(PositionTrackingService.ACTION_STOP))
            } catch (_: Exception) {}
            return
        }
        try {
            if (active && !tracking) {
                androidx.core.content.ContextCompat.startForegroundService(context,
                    Intent(context, PositionTrackingService::class.java).setAction(PositionTrackingService.ACTION_START))
            } else if (!active && tracking) {
                context.startService(Intent(context, PositionTrackingService::class.java).setAction(PositionTrackingService.ACTION_STOP))
            }
        } catch (_: Exception) {
            // background start not allowed: MainActivity.syncPositionTrackWithBand() follows on the next resume
        }
    }
}

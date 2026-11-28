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
        if (!PositionTracking.isEnabled(context)) return
        val tracking = PositionTracking.activeSession(context) != null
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

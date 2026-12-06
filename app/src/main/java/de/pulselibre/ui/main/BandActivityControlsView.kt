package de.pulselibre.ui.main

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.TextView
import de.pulselibre.ActivityEndButtonPolicy
import de.pulselibre.AppPalette
import de.pulselibre.PlIcon
import de.pulselibre.R

/** Renders band activity state and end-action availability; the Activity owns the action itself. */
internal class BandActivityControlsView(
    context: Context,
    private val palette: AppPalette,
    private val mutedColor: Int,
    dp: (Int) -> Int,
    onEndRequested: () -> Unit,
) {
    private val views = MainScreenViewFactory(context, palette, dp)

    val activityStatus: TextView = views.text(
        context.getString(R.string.band_activity_running),
        14f,
        palette.ink,
        true,
    ).apply {
        setPadding(0, dp(12), 0, dp(4)) // The group tile provides the side padding.
        tag = "band_activity_state"
        visibility = View.GONE
    }

    val endAction: TextView = MainActionButtonBuilder(context, palette, dp).build(
        context.getString(R.string.band_activity_end_button),
        primary = true,
        icon = PlIcon.HISTORY,
        action = onEndRequested,
    )

    fun render(
        activityRunning: Boolean,
        endInProgress: Boolean,
        manualSync: Boolean,
        automaticSync: Boolean,
    ) {
        activityStatus.visibility = if (activityRunning) View.VISIBLE else View.GONE
        // #1034: only while an activity runs (or its end is being processed); no greyed-out button otherwise
        endAction.visibility = if (activityRunning || endInProgress) View.VISIBLE else View.GONE
        val enabled = ActivityEndButtonPolicy.isEnabled(
            activityRunning = activityRunning,
            endInProgress = endInProgress,
            manualSync = manualSync,
            automaticSync = automaticSync,
        )
        endAction.isEnabled = enabled
        endAction.alpha = if (enabled) 1f else 0.48f
        endAction.setTextColor(if (enabled) Color.WHITE else mutedColor)
        endAction.background = views.rounded(if (enabled) palette.primary else palette.card, 14)
    }
}

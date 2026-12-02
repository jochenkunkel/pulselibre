package de.pulselibre.ui.device

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import de.pulselibre.AppPalette

/** Builds a passive-scan result row from its already formatted diagnostic description. */
internal class DeviceScanRowBuilder(
    private val context: Context,
    private val palette: AppPalette,
    private val dp: (Int) -> Int,
) {
    fun build(description: String) = TextView(context).apply {
        text = description
        textSize = 14f
        setTextColor(palette.ink)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply {
            setColor(palette.card)
            cornerRadius = dp(16).toFloat()
        }
        contentDescription = description
        isClickable = false
    }
}

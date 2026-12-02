package de.pulselibre.ui.main

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import de.pulselibre.AppPalette

/** Small themed view primitives shared by the main screen's content builder. */
internal class MainScreenViewFactory(
    private val context: Context,
    private val palette: AppPalette,
    private val dp: (Int) -> Int,
) {
    fun text(value: String, size: Float, color: Int = palette.ink, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
        }

    fun rounded(color: Int, radius: Int = 20) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
}

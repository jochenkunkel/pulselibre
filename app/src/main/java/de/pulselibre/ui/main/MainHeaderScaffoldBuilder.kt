package de.pulselibre.ui.main

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import de.pulselibre.AppPalette
import de.pulselibre.HeaderBackdropDrawable
import de.pulselibre.HeaderBrandView
import de.pulselibre.PulseLogoView

internal data class MainHeaderScaffold(
    val backdrop: LinearLayout,
    val brandRow: LinearLayout,
    val logo: PulseLogoView,
    val titleSpace: View,
    val brand: HeaderBrandView,
)

/**
 * Builds the fixed-size backdrop and brand row. The backdrop scrolls behind the pinned overlay without changing its
 * size, avoiding layout feedback and the old header flicker. Status controls and their live state belong to the Activity.
 */
internal class MainHeaderScaffoldBuilder(
    private val context: Context,
    private val palette: AppPalette,
    private val dp: (Int) -> Int,
) {
    fun build(onOpenActivity: () -> Unit): MainHeaderScaffold {
        val titleSpace = View(context)
        val backdrop = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // Bottom space leaves the mountain ridges visible (#124).
            setPadding(dp(14), dp(6), dp(8), dp(36))
            minimumHeight = dp(136)
            background = HeaderBackdropDrawable(context, palette.dark)
            addView(titleSpace, LinearLayout.LayoutParams(-1, dp(52)))
        }
        val brandRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(4), dp(4))
            minimumHeight = dp(58)
        }
        // #801: the mark pulses while a band activity runs and opens that activity's controls.
        val logo = PulseLogoView(context).apply {
            setOnClickListener { if (activityRunning) onOpenActivity() }
            // Without a running activity it is decoration, with no label or touch target.
            isClickable = false
            isFocusable = false
            minimumHeight = dp(36)
            minimumWidth = dp(36)
        }
        val brand = HeaderBrandView(context, logo)
        brandRow.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        backdrop.addView(brandRow)
        return MainHeaderScaffold(backdrop, brandRow, logo, titleSpace, brand)
    }
}

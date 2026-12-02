package de.pulselibre.ui.main

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import de.pulselibre.AppPalette
import de.pulselibre.DesignTokens
import de.pulselibre.PlIcon
import de.pulselibre.R

/** Builds the two dashboard links and delegates their destination actions to the host screen. */
internal class MainDashboardTeaserBuilder(
    private val context: Context,
    private val palette: AppPalette,
    private val dp: (Int) -> Int,
    private val onOpenAnalyses: () -> Unit,
    private val onOpenDayTimeline: () -> Unit,
) {
    fun build(): List<View> = listOf(
        teaser(
            tag = "analysen_teaser",
            contentDescription = context.getString(R.string.main_trend_link_cd),
            icon = PlIcon.FITNESS,
            title = context.getString(R.string.main_trend_link_title),
            subtitle = context.getString(R.string.main_trend_link_text),
            onClick = onOpenAnalyses,
        ),
        teaser(
            tag = "day_timeline_teaser",
            contentDescription = context.getString(R.string.main_day_link_cd),
            icon = PlIcon.ACTIVITY_CALENDAR,
            title = context.getString(R.string.main_day_link_title),
            subtitle = context.getString(R.string.main_day_link_text),
            onClick = onOpenDayTimeline,
        ),
    )

    private fun teaser(
        tag: String,
        contentDescription: String,
        icon: PlIcon,
        title: String,
        subtitle: String,
        onClick: () -> Unit,
    ) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        this.tag = tag
        minimumHeight = dp(56)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = GradientDrawable().apply {
            setColor(palette.card)
            cornerRadius = dp(20).toFloat()
        }
        isClickable = true
        isFocusable = true
        this.contentDescription = contentDescription
        addView(PlIcon.view(context, icon, 24, palette.accent), LinearLayout.LayoutParams(dp(24), dp(24)).apply {
            marginEnd = dp(12)
        })
        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, DesignTokens.GROUP_TITLE_SP, palette.ink, bold = true).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            addView(text(subtitle, 12f, palette.muted).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }
        addView(textColumn, LinearLayout.LayoutParams(0, -2, 1f))
        setOnClickListener { onClick() }
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
            if (bold) setTypeface(null, Typeface.BOLD)
        }
}

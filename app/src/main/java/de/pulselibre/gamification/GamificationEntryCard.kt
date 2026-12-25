package de.pulselibre.gamification

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import de.pulselibre.AppPalette
import de.pulselibre.PlIcon
import de.pulselibre.R

/** Compact home-screen entry to the standalone challenge area; no data read in the view itself. */
internal fun buildGamificationEntryCard(context: Context, palette: AppPalette, dp: (Int) -> Int, onClick: () -> Unit): LinearLayout =
    LinearLayout(context).apply {
        tag = "gamification_entry"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = GradientDrawable().apply {
            setColor(palette.card)
            cornerRadius = dp(20).toFloat()
        }
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.gm_entry_cd)
        addView(PlIcon.view(context, PlIcon.ACTIVITY_CALENDAR, 24, palette.accent), LinearLayout.LayoutParams(dp(24), dp(24)).apply {
            marginEnd = dp(12)
        })
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = context.getString(R.string.gm_entry_title)
                textSize = 15f
                setTextColor(palette.ink)
                setTypeface(null, Typeface.BOLD)
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            addView(TextView(context).apply {
                text = context.getString(R.string.gm_entry_text)
                textSize = 12f
                setTextColor(palette.muted)
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }
        addView(column, LinearLayout.LayoutParams(0, -2, 1f))
        addView(TextView(context).apply {
            text = context.getString(R.string.gm_open)
            textSize = 13f
            setTextColor(palette.accent)
            setTypeface(null, Typeface.BOLD)
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(-2, -2))
        setOnClickListener { onClick() }
    }

package de.pulselibre.ui.main

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.View
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import de.pulselibre.AppPalette
import de.pulselibre.R

/** Builds the compact, expandable history-sync diagnostic and its explicit accessibility action. */
internal class HistorySyncStatusViewBuilder(
    private val context: Context,
    private val palette: AppPalette,
    private val initialText: String,
    private val dp: (Int) -> Int,
) {
    fun build(): TextView = TextView(context).apply {
        text = initialText
        textSize = 13f
        setTextColor(palette.muted)
        includeFontPadding = false
        setPadding(dp(12), dp(10), dp(12), dp(10))
        // Inner box inside the history tile: sub-group look (FoldTiles.Level.SUB).
        background = GradientDrawable().apply {
            setColor(palette.tinted)
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), palette.track)
        }
        contentDescription = text.toString()
        maxLines = PREVIEW_LINES
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        setOnClickListener {
            val expanded = maxLines == Int.MAX_VALUE
            maxLines = if (expanded) PREVIEW_LINES else Int.MAX_VALUE
            ellipsize = if (expanded) TextUtils.TruncateAt.END else null
        }
        ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: AccessibilityNodeInfoCompat,
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(
                    AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_CLICK,
                        context.getString(R.string.main_hist_status_toggle),
                    ),
                )
            }
        })
    }

    private companion object {
        const val PREVIEW_LINES = 4
    }
}

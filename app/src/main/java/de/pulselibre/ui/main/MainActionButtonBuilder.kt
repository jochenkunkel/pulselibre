package de.pulselibre.ui.main

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import de.pulselibre.AppPalette
import de.pulselibre.PlIcon

/** Creates consistent main-screen action buttons and delegates each action to its owner. */
internal class MainActionButtonBuilder(
    private val context: Context,
    private val palette: AppPalette,
    private val dp: (Int) -> Int,
) {
    fun build(
        label: String,
        primary: Boolean = true,
        icon: PlIcon? = null,
        action: () -> Unit,
    ) = TextView(context).apply {
        text = label
        if (icon != null) {
            val drawable = ContextCompat.getDrawable(context, icon.res)!!.mutate()
            DrawableCompat.setTint(drawable, if (primary) Color.WHITE else palette.accent)
            val size = dp(22)
            drawable.setBounds(0, 0, size, size)
            setCompoundDrawablesRelative(drawable, null, null, null)
            compoundDrawablePadding = dp(8)
            contentDescription = icon.label
        }
        textSize = 15f
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(if (primary) Color.WHITE else palette.accent)
        background = GradientDrawable().apply {
            setColor(if (primary) palette.primary else palette.tinted)
            cornerRadius = dp(14).toFloat()
        }
        minHeight = dp(52)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }
}

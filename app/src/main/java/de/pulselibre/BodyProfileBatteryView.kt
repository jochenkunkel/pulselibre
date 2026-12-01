package de.pulselibre

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.NumberFormat

/** Profile avatar with a compact Body Battery overlay; the status ring remains owned by the avatar. */
internal class BodyProfileBatteryView(
    context: Context,
    avatarSizeDp: Int,
    textColor: Int,
    iconColor: Int
) : FrameLayout(context) {
    val avatar = BodyProfileAvatarView(context)
    private val value = TextView(context).apply {
        tag = "body_battery_percent"
        textSize = 10f
        setTypeface(null, android.graphics.Typeface.BOLD)
        setTextColor(textColor)
        includeFontPadding = false
        maxLines = 1
    }
    private val percentFormat = NumberFormat.getPercentInstance(resources.configuration.locales[0])
    private var current: Int? = null

    init {
        fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
        addView(avatar, LayoutParams(dp(avatarSizeDp), dp(avatarSizeDp)))

        val overlay = LinearLayout(context).apply {
            tag = "body_battery_overlay"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(3), dp(1), dp(3), dp(1))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(0xD91B1230.toInt())
            }
            elevation = dp(2).toFloat()
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(PlIcon.view(context, PlIcon.BODY_BATTERY, 11, iconColor).apply {
                tag = "body_battery_icon"
            }, LayoutParams(dp(11), dp(11)).apply { marginEnd = dp(2) })
            addView(value, LayoutParams(-2, -2))
        }
        addView(overlay, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            // Inset the badge from the circular rim; it sits over the avatar image, not the animated ring.
            bottomMargin = dp(7)
        })
        renderValue(null)
    }

    fun setBodyBattery(measurement: Int?) {
        val valid = measurement?.takeIf { it in 0..100 }
        if (valid == current) return
        current = valid
        avatar.setBodyBattery(valid)
        renderValue(valid)
    }

    private fun renderValue(level: Int?) {
        val label = level?.let { percentFormat.format(it / 100.0) } ?: "–"
        value.text = label
        value.contentDescription = if (level == null) {
            "${context.getString(R.string.metric_body_battery)}: ${context.getString(R.string.main_measurement_missing)}"
        } else {
            "${context.getString(R.string.metric_body_battery)}: $label"
        }
        value.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
}

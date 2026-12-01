package de.pulselibre

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.text.NumberFormat

/** Avatar and numeric Body Battery readout share the very same validated device measurement. */
internal class BodyProfileBatteryView(
    context: Context,
    avatarSizeDp: Int,
    textColor: Int,
    iconColor: Int
) : LinearLayout(context) {
    val avatar = BodyProfileAvatarView(context)
    private val value = TextView(context).apply {
        tag = "body_battery_percent"
        textSize = 12f
        setTypeface(null, Typeface.BOLD)
        setTextColor(textColor)
        includeFontPadding = false
        maxLines = 1
    }
    private val stressValue = TextView(context).apply {
        tag = "stress_level"
        textSize = 12f
        setTypeface(null, Typeface.BOLD)
        setTextColor(textColor)
        includeFontPadding = false
        maxLines = 1
    }
    private val percentFormat = NumberFormat.getPercentInstance(resources.configuration.locales[0])
    private var current: Int? = null
    private var currentStress: Int? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
        addView(avatar, LayoutParams(dp(avatarSizeDp), dp(avatarSizeDp)))
        val readout = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            addView(PlIcon.view(context, PlIcon.BODY_BATTERY, 16, iconColor), LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(2) })
            addView(value, LayoutParams(-2, -2))
            addView(TextView(context).apply {
                text = " – "
                textSize = 12f
                setTextColor(textColor)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(-2, -2))
            addView(PlIcon.view(context, PlIcon.STRESS, 16, iconColor), LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(2) })
            addView(stressValue, LayoutParams(-2, -2))
        }
        addView(readout, LayoutParams(-2, -2).apply { topMargin = dp(3) })
        renderValue(null)
        renderStress(null)
    }

    fun setBodyBattery(measurement: Int?) {
        val valid = measurement?.takeIf { it in 0..100 }
        if (valid == current) return
        current = valid
        avatar.setBodyBattery(valid)
        renderValue(valid)
    }

    fun setStress(measurement: Int?) {
        val valid = measurement?.takeIf { it in 0..100 }
        if (valid == currentStress) return
        currentStress = valid
        renderStress(valid)
    }

    private fun renderStress(level: Int?) {
        val label = level?.toString() ?: "–"
        stressValue.text = label
        stressValue.contentDescription = "${PlIcon.STRESS.label}: $label"
        stressValue.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private fun renderValue(level: Int?) {
        val label = level?.let { percentFormat.format(it / 100.0) } ?: "–"
        value.text = label
        value.contentDescription = "${context.getString(R.string.metric_body_battery)}: $label"
        value.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
}

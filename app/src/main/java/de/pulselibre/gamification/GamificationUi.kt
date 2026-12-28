package de.pulselibre.gamification

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import de.pulselibre.AppPalette
import de.pulselibre.R

/** Shared view helpers for the isolated gamification screens (Light/Dark, TalkBack, 48dp targets). */
internal class GamificationUi(private val context: Context) {
    val palette: AppPalette = AppPalette.of(context)

    fun dp(value: Int): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun text(
        value: String,
        size: Float = 15f,
        color: Int = palette.ink,
        bold: Boolean = false,
    ): TextView = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
        includeFontPadding = false
    }

    fun card(orientation: Int = LinearLayout.VERTICAL): LinearLayout = LinearLayout(context).apply {
        this.orientation = orientation
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            setColor(palette.card)
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), palette.track)
        }
    }

    fun cardBackground(): GradientDrawable = GradientDrawable().apply {
        setColor(palette.card)
        cornerRadius = dp(20).toFloat()
        setStroke(dp(1), palette.track)
    }

    fun sectionTitle(value: String, tagName: String? = null): TextView = text(value, 18f, palette.ink, true).apply {
        setPadding(dp(2), dp(10), dp(2), dp(6))
        if (tagName != null) tag = tagName
    }

    fun button(label: String, primary: Boolean = false, tagName: String? = null, onClick: () -> Unit): Button =
        Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            minHeight = dp(48)
            contentDescription = label
            setTextColor(if (primary) Color.WHITE else palette.accent)
            background = GradientDrawable().apply {
                setColor(if (primary) palette.primary else palette.tinted)
                cornerRadius = dp(12).toFloat()
                if (!primary) setStroke(dp(1), palette.track)
            }
            if (tagName != null) tag = tagName
            setOnClickListener { onClick() }
        }

    fun switchRow(label: String, checked: Boolean, tagName: String? = null, enabled: Boolean = true): SwitchCompat =
        SwitchCompat(context).apply {
            text = label
            isChecked = checked
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.55f
            setTextColor(palette.ink)
            minimumHeight = dp(48)
            contentDescription = label
            if (tagName != null) tag = tagName
        }

    fun inputField(
        label: String,
        value: String,
        numeric: Boolean = true,
        decimal: Boolean = false,
    ): Pair<LinearLayout, android.widget.EditText> {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        box.addView(text(label, 12f, palette.muted))
        val edit = android.widget.EditText(context).apply {
            setSingleLine(true)
            inputType = if (numeric) {
                android.text.InputType.TYPE_CLASS_NUMBER or
                    (if (decimal) android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
            } else {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            }
            setText(value)
            textSize = 15f
            setTextColor(palette.ink)
            minimumHeight = dp(48)
            contentDescription = label
        }
        box.addView(edit)
        return box to edit
    }

    fun dividerSpace(height: Int = 8): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(height))
    }

    fun goalProgressBar(current: Double, target: Double, satisfied: Boolean): View {
        val progress = if (target > 0.0) (current / target).coerceIn(0.0, 1.0) else 0.0
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            minimumHeight = dp(8)
        }
        val total = 1000
        val filled = (progress * total).toInt().coerceIn(0, total)
        for (index in 0 until 2) {
            row.addView(View(context).apply {
                background = GradientDrawable().apply {
                    setColor(if (satisfied) palette.indicator else if (index == 0 && filled > 0) palette.accent else palette.track)
                    cornerRadius = dp(4).toFloat()
                }
            }, LinearLayout.LayoutParams(0, dp(6), if (index == 0) (if (filled == 0) 0.0001f else filled.toFloat() / total) else (if (filled >= total) 0.0001f else (total - filled).toFloat() / total)).apply {
                if (index == 0 && filled > 0) marginEnd = dp(2)
            })
        }
        row.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        return row
    }

    fun colorForState(state: DayState): Int = when (state) {
        DayState.REACHED -> palette.indicator
        DayState.PAUSED -> palette.accent
        DayState.NOT_REACHED -> palette.pulse
        DayState.OPEN, DayState.UNKNOWN -> palette.muted
    }

    fun dayStateLabel(state: DayState): String = context.getString(when (state) {
        DayState.REACHED -> R.string.gm_streak_today_reached
        DayState.PAUSED -> R.string.gm_streak_paused
        DayState.NOT_REACHED -> R.string.gm_streak_missed
        DayState.UNKNOWN -> R.string.gm_streak_unknown
        DayState.OPEN -> R.string.gm_streak_today_open
    })

    fun goalLabel(goal: GoalSpec): String {
        val base = when (goal.kind) {
            GoalKind.ACTIVITY_COUNT -> context.getString(R.string.gm_goal_activity_count)
            GoalKind.TOTAL_DISTANCE_METERS -> context.getString(R.string.gm_goal_distance)
            GoalKind.TOTAL_DURATION_SECONDS -> context.getString(R.string.gm_goal_duration)
            GoalKind.ACTIVE_CALORIES_KCAL -> context.getString(R.string.gm_goal_calories)
            GoalKind.STEPS -> context.getString(R.string.gm_goal_steps)
            GoalKind.DISTINCT_SPORTS -> context.getString(R.string.gm_goal_distinct_sports)
            GoalKind.DISTINCT_ACTIVE_DAYS -> context.getString(R.string.gm_goal_active_days)
            GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> context.getString(R.string.gm_goal_sports_each)
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> context.getString(R.string.gm_goal_single_activity)
        }
        return base
    }

    fun toast(message: String) {
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
    }

    fun setMargins(view: View, top: Int = 0, bottom: Int = 0) {
        (view.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            params.topMargin = dp(top)
            params.bottomMargin = dp(bottom)
        }
    }

    fun fullWidth(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    fun horizontal(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
}

package de.pulselibre.gamification

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import de.pulselibre.R
import java.time.DayOfWeek
import java.time.LocalDate

/** Pure presentation rules for the #1438 home streak card. All values come from the loaded evaluation only. */
internal object StreakCardModel {
    fun displayDays(evaluation: StreakEvaluation): Int =
        if (evaluation.currentStreak > 0) evaluation.currentStreak else evaluation.longestStreak

    /** Ring fill is only meaningful with a known value and effective goal; unknown/paused never claims success. */
    fun progressFraction(evaluation: StreakEvaluation): Float? {
        if (evaluation.todayState == DayState.UNKNOWN || evaluation.todayState == DayState.PAUSED) return null
        val value = evaluation.todayValue?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val goal = evaluation.todayGoal?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        return (value / goal).coerceIn(0.0, 1.0).toFloat()
    }

    fun daySymbol(state: DayState): String = when (state) {
        DayState.REACHED -> "✓"
        DayState.UNKNOWN -> "–"
        DayState.NOT_REACHED -> "✕"
        DayState.OPEN -> "○"
        DayState.PAUSED -> "Ⅱ"
    }

    fun weekdayLabel(context: Context, day: LocalDate): String {
        val weekday = requireNotNull(day.dayOfWeek)
        return context.getString(when (weekday) {
            DayOfWeek.MONDAY -> R.string.an_wd_mo
            DayOfWeek.TUESDAY -> R.string.an_wd_di
            DayOfWeek.WEDNESDAY -> R.string.an_wd_mi
            DayOfWeek.THURSDAY -> R.string.an_wd_do
            DayOfWeek.FRIDAY -> R.string.an_wd_fr
            DayOfWeek.SATURDAY -> R.string.an_wd_sa
            DayOfWeek.SUNDAY -> R.string.an_wd_so
        })
    }

    fun dayStatusLabel(context: Context, state: DayState, today: Boolean): String = context.getString(when (state) {
        DayState.REACHED -> if (today) R.string.gm_streak_today_reached else R.string.gm_streak_day_reached
        DayState.OPEN -> if (today) R.string.gm_streak_today_open else R.string.gm_streak_day_open
        DayState.NOT_REACHED -> R.string.gm_streak_missed
        DayState.UNKNOWN -> R.string.gm_streak_unknown
        DayState.PAUSED -> R.string.gm_streak_paused
    })

    fun unitLabel(context: Context, metric: StreakMetric): String = when (metric) {
        StreakMetric.STEPS -> context.getString(R.string.gm_streak_unit_steps)
        StreakMetric.ACTIVE_CALORIES_KCAL -> context.getString(R.string.gm_streak_unit_calories)
        StreakMetric.ACTIVE_MINUTES -> context.getString(R.string.gm_streak_unit_minutes)
        StreakMetric.ENERGY_LEVEL -> ""
    }

    fun metricSubtitle(context: Context, metric: StreakMetric): String = when (metric) {
        StreakMetric.STEPS -> context.getString(R.string.gm_streak_subtitle_steps)
        else -> GamificationFormatting.metricLabel(context, metric)
    }

    fun valueText(context: Context, metric: StreakMetric, value: Double?): String =
        if (value == null) "–" else GamificationFormatting.goalDisplay(context, metric, value)

    fun phrase(context: Context, evaluation: StreakEvaluation, plan: StreakSharePlan): String {
        val days = displayDays(evaluation)
        if (days <= 0) return ""
        return when {
            evaluation.currentStreak > 0 && plan.unbrokenFixedGoal ->
                context.resources.getQuantityString(R.plurals.gm_streak_phrase_in_a_row, days)
            evaluation.currentStreak == 0 && evaluation.longestStreak > 0 -> context.getString(R.string.gm_streak_phrase_record)
            plan.containsPause -> context.getString(R.string.gm_streak_phrase_paused)
            days == 1 -> context.getString(R.string.gm_streak_phrase_success_day)
            else -> context.getString(R.string.gm_streak_phrase_success_days)
        }
    }

    fun dayColor(state: DayState, dark: Boolean, positive: Int, accent: Int, pulse: Int, muted: Int): Int =
        when (state) {
            DayState.REACHED -> if (dark) de.pulselibre.DesignTokens.MINT else positive
            DayState.PAUSED -> accent
            DayState.NOT_REACHED -> pulse
            DayState.OPEN, DayState.UNKNOWN -> muted
        }
}

/** Static circular progress track; accessibility text lives on the surrounding container. */
internal class StreakProgressRingView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val bounds = RectF()
    private var fraction: Float? = null
    private var progressColor: Int = Color.WHITE
    private var trackColor: Int = 0x44FFFFFF

    fun setState(fraction: Float?, progressColor: Int, trackColor: Int) {
        if (this.fraction == fraction && this.progressColor == progressColor && this.trackColor == trackColor) return
        this.fraction = fraction
        this.progressColor = progressColor
        this.trackColor = trackColor
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val stroke = size * 0.095f
        val radius = size / 2f - stroke / 2f - 1f
        val cx = width / 2f
        val cy = height / 2f
        paint.strokeWidth = stroke
        paint.color = trackColor
        canvas.drawCircle(cx, cy, radius, paint)
        val value = fraction ?: return
        if (value <= 0f) return
        paint.color = progressColor
        bounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(bounds, -90f, 360f * value.coerceIn(0f, 1f), false, paint)
    }
}

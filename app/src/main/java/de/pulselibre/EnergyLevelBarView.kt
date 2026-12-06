package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.NumberFormat

/** #1022: the #951 forecast as a compact balance trend inside the body profile card (no own background or frame). */
internal class EnergyLevelBarView(
    context: Context,
    textColor: Int,
    secondaryColor: Int,
    accentColor: Int,
) : LinearLayout(context) {
    private val status = TextView(context).apply {
        tag = "energy_level_status"
        textSize = 12f
        setTextColor(textColor)
        includeFontPadding = false
        // trend on the first line, qualifiers (uncertain, assumed diet) on their own line so they are never cut (#1032)
        maxLines = 4
    }
    private val scale = EnergyScaleView(context).apply {
        tag = "energy_level_bar"
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private var forecast: EnergyLevelForecast.Result? = null
    private var infoClick: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        tag = "energy_level_row"
        setPadding(0, 0, 0, 0)
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES

        val heading = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        heading.addView(PlIcon.view(context, PlIcon.CALORIES, 16, accentColor), LayoutParams(dp(16), dp(16)).apply {
            marginEnd = dp(4)
        })
        heading.addView(TextView(context).apply {
            text = context.getString(R.string.energy_title)
            textSize = 12f
            setTextColor(secondaryColor)
            includeFontPadding = false
            maxLines = 1
        }, LayoutParams(-2, -2))
        heading.addView(TextView(context).apply {
            tag = "energy_level_subtitle"
            text = context.getString(R.string.energy_balance_subtitle)
            textSize = 10f
            setTextColor(secondaryColor)
            includeFontPadding = false
            maxLines = 1
        }, LayoutParams(-2, -2).apply { marginStart = dp(4) })
        // #1032: the status gets its own full-width line below; in the heading it had a third of the width and was cut
        heading.addView(View(context), LayoutParams(0, 0, 1f))
        heading.addView(FrameLayout(context).apply {
            tag = "energy_level_info"
            contentDescription = context.getString(R.string.energy_info_cd)
            isFocusable = true
            isClickable = true
            addView(PlIcon.view(context, PlIcon.INFO, 18, secondaryColor), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            setOnClickListener { infoClick?.invoke() }
        }, LayoutParams(dp(48), dp(48)))
        addView(heading, LayoutParams(-1, -2))
        addView(status, LayoutParams(-1, -2).apply { marginStart = dp(20); topMargin = -dp(10); bottomMargin = dp(4) })
        addView(scale, LayoutParams(-1, dp(10)).apply { topMargin = dp(1) })
        // #1022: zones are labelled in text, never by colour alone
        val labels = LinearLayout(context).apply { orientation = HORIZONTAL }
        labels.addView(label(R.string.energy_zone_deficit, EnergyScaleView.LEFT, Gravity.START), LayoutParams(0, -2, 1f))
        labels.addView(label(R.string.energy_zone_balance, secondaryColor, Gravity.CENTER), LayoutParams(0, -2, 1f))
        labels.addView(label(R.string.energy_zone_surplus, EnergyScaleView.RIGHT, Gravity.END), LayoutParams(0, -2, 1f))
        addView(labels, LayoutParams(-1, -2).apply { topMargin = dp(1) })
        setOnClickListener { infoClick?.invoke() }
        setForecast(null)
    }

    private fun label(id: Int, color: Int, gravity: Int) = TextView(context).apply {
        text = context.getString(id)
        textSize = 9f
        setTextColor(color)
        this.gravity = gravity
        includeFontPadding = false
        maxLines = 1
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun onInfoClick(listener: () -> Unit) { infoClick = listener }

    fun setForecast(value: EnergyLevelForecast.Result?) {
        forecast = value
        visibility = if (value?.reason == "display_disabled") View.GONE else View.VISIBLE
        val statusText = when (value?.status) {
            EnergyLevelForecast.Status.RELAX -> context.getString(R.string.energy_status_relax)
            EnergyLevelForecast.Status.LIKELY -> context.getString(R.string.energy_status_likely)
            EnergyLevelForecast.Status.MOVE -> context.getString(R.string.energy_status_move)
            EnergyLevelForecast.Status.UNAVAILABLE, null -> context.getString(reasonText(value?.reason))
        }
        val qualityText = when (value?.quality) {
            EnergyLevelForecast.Quality.GOOD -> context.getString(R.string.energy_quality_good, value.calibrationDays)
            EnergyLevelForecast.Quality.LIMITED -> context.getString(R.string.energy_quality_limited)
            EnergyLevelForecast.Quality.NONE, null -> ""
        }
        val trend = EnergyBalanceTrend.of(value)
        val trendText = when (trend?.zone) {
            EnergyBalanceTrend.Zone.DEFICIT -> context.getString(R.string.energy_trend_deficit)
            EnergyBalanceTrend.Zone.BALANCE -> context.getString(R.string.energy_trend_balance)
            EnergyBalanceTrend.Zone.SURPLUS -> context.getString(R.string.energy_trend_surplus)
            null -> if (value == null || value.status == EnergyLevelForecast.Status.UNAVAILABLE) statusText
                else context.getString(R.string.energy_trend_none)
        }
        val parts = listOfNotNull(trendText,
            context.getString(R.string.energy_trend_uncertain).takeIf { trend?.uncertain == true },
            context.getString(R.string.energy_trend_assumed_diet).takeIf { trend?.assumedNormalDiet == true },
            context.getString(R.string.energy_formula_default_marker).takeIf { value?.formulaDefaulted == true })
        status.text = listOf(parts.first(), parts.drop(1).joinToString(" · "))
            .filter { it.isNotBlank() }.joinToString("\n")
        scale.setTrend(trend)
        contentDescription = context.getString(R.string.energy_accessibility, parts.joinToString(", "),
            listOf(statusText, qualityText).filter { it.isNotBlank() }.joinToString(". "))
    }

    fun explanation(): String {
        val current = forecast
        val unavailable = current?.status == EnergyLevelForecast.Status.UNAVAILABLE || current == null
        val number = NumberFormat.getIntegerInstance(resources.configuration.locales[0])
        val info = buildString {
            append(context.getString(R.string.energy_info_intro))
            if (unavailable) {
                append("\n\n")
                append(context.getString(reasonText(current?.reason)))
            } else {
                append("\n\n")
                append(context.getString(R.string.energy_info_values,
                    number.format(current.bmrKcal ?: 0), number.format(current.measuredActiveKcal ?: 0),
                    number.format(current.baselineActiveKcal ?: 0), number.format(current.projectedActiveKcal ?: 0),
                    number.format((current.bmrKcal ?: 0) + (current.projectedActiveKcal ?: 0)),
                    number.format(current.targetActiveKcal ?: 0), current.uncertaintyKcal?.let(number::format) ?: "–"))
                append("\n")
                append(if (current.targetSource == "intake")
                    context.getString(R.string.energy_info_target_intake, current.targetDeficitKcal)
                else context.getString(R.string.energy_info_target_baseline, current.targetDeficitKcal))
                val source = if (current.source == "live") context.getString(R.string.energy_source_live)
                    else context.getString(R.string.energy_source_history)
                val measuredTime = current.measuredAt?.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm", resources.configuration.locales[0])) ?: "–"
                append("\n")
                append(context.getString(R.string.energy_info_source, source, measuredTime))
                append("\n\n")
                append(if (current.quality == EnergyLevelForecast.Quality.GOOD)
                    context.getString(R.string.energy_info_calibrated, current.calibrationDays)
                else context.getString(R.string.energy_info_assumed))
                append("\n\n")
                append(context.getString(R.string.energy_info_no_double_count))
                if (current.formulaDefaulted) {
                    append("\n\n")
                    append(context.getString(R.string.energy_info_formula_default))
                }
            }
            append("\n\n")
            append(context.getString(R.string.energy_info_limit))
        }
        return info
    }

    private fun reasonText(reason: String?): Int = when (reason) {
        "display_disabled" -> R.string.energy_disabled
        "goal_disabled" -> R.string.energy_goal_disabled
        "active_energy_missing" -> R.string.energy_missing_measurement
        "baseline_missing" -> R.string.energy_missing_baseline
        "intake_target_invalid" -> R.string.energy_missing_intake_target
        else -> R.string.energy_missing_profile
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
}

/**
 * #1022: centred, diverging balance scale: deficit tendency left, balance in the middle, surplus tendency right.
 * Without a trend no marker is drawn; an uncertain trend gets a soft, translucent marker.
 */
private class EnergyScaleView(context: Context) : View(context) {
    private val track = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markerOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF241A36.toInt(); strokeCap = Paint.Cap.ROUND }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeCap = Paint.Cap.ROUND }
    private var trend: EnergyBalanceTrend.Trend? = null
    private var gradient: Shader? = null
    private val density get() = resources.displayMetrics.density

    init { minimumHeight = (8 * density + 0.5f).toInt() }

    fun setTrend(value: EnergyBalanceTrend.Trend?) { trend = value; invalidate() }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val height = 5f * density
        val top = (h - height) / 2f
        track.set(0f, top, w.toFloat(), top + height)
        gradient = if (w > 0) LinearGradient(track.left, 0f, track.right, 0f,
            intArrayOf(LEFT, MIDDLE, MIDDLE, RIGHT), floatArrayOf(0f, 0.4f, 0.6f, 1f), Shader.TileMode.CLAMP) else null
        markerOutline.strokeWidth = 3f * density
        marker.strokeWidth = density
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val t = trend
        paint.shader = if (t == null) null else gradient
        paint.color = if (t == null) 0x557F7889 else Color.WHITE
        canvas.drawRoundRect(track, track.height() / 2f, track.height() / 2f, paint)
        // centre tick: the balance point is always visible
        paint.shader = null; paint.color = 0x99FFFFFF.toInt()
        canvas.drawRect(track.centerX() - density / 2f, track.top - density, track.centerX() + density / 2f, track.bottom + density, paint)
        if (t == null) return
        val half = markerOutline.strokeWidth / 2f
        val x = (track.centerX() + track.width() / 2f * t.position).coerceIn(track.left + half, track.right - half)
        val alpha = if (t.uncertain) 110 else 255
        markerOutline.alpha = alpha; marker.alpha = alpha
        canvas.drawLine(x, half, x, height - half, markerOutline)
        canvas.drawLine(x, half, x, height - half, marker)
    }

    companion object {
        /** Turquoise/green left, neutral lavender-grey middle, amber/coral right (#1022). */
        const val LEFT = 0xFF2BB5A0.toInt()
        const val MIDDLE = 0xFF9A93B0.toInt()
        const val RIGHT = 0xFFEF8A4B.toInt()
    }
}

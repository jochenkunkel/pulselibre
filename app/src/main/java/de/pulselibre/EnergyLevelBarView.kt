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

/** Compact left-to-right movement-goal forecast, kept independent from the existing stress scale. */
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
        maxLines = 2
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
        setPadding(0, dp(4), 0, 0)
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
        heading.addView(status, LayoutParams(0, -2, 1f).apply { marginStart = dp(7) })
        heading.addView(FrameLayout(context).apply {
            tag = "energy_level_info"
            contentDescription = context.getString(R.string.energy_info_cd)
            isFocusable = true
            isClickable = true
            addView(PlIcon.view(context, PlIcon.INFO, 18, secondaryColor), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            setOnClickListener { infoClick?.invoke() }
        }, LayoutParams(dp(48), dp(48)))
        addView(heading, LayoutParams(-1, -2))
        addView(scale, LayoutParams(-1, dp(12)).apply { topMargin = dp(2) })
        val labels = LinearLayout(context).apply { orientation = HORIZONTAL }
        labels.addView(label(R.string.energy_label_exceeded, 0xFF53D7A4.toInt(), Gravity.START), LayoutParams(0, -2, 1f))
        labels.addView(label(R.string.energy_label_likely, secondaryColor, Gravity.CENTER), LayoutParams(0, -2, 1f))
        labels.addView(label(R.string.energy_label_unlikely, 0xFF8DBBFF.toInt(), Gravity.END), LayoutParams(0, -2, 1f))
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
        val parts = listOfNotNull(statusText, qualityText.takeIf { it.isNotBlank() },
            context.getString(R.string.energy_formula_default_marker).takeIf { value?.formulaDefaulted == true })
        status.text = parts.joinToString(" · ")
        scale.setScore(value?.score?.takeIf { value.status != EnergyLevelForecast.Status.UNAVAILABLE })
        contentDescription = context.getString(R.string.energy_accessibility, statusText, qualityText)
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

/** Green at left means the movement target is met; the marker travels left as the forecast improves. */
private class EnergyScaleView(context: Context) : View(context) {
    private val track = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x66FFFFFF }
    private val markerOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF241A36.toInt(); strokeCap = Paint.Cap.ROUND }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeCap = Paint.Cap.ROUND }
    private var score: Int? = null
    private var gradient: Shader? = null
    private val density get() = resources.displayMetrics.density

    init { minimumHeight = (8 * density + 0.5f).toInt() }

    fun setScore(value: Int?) { score = value?.coerceIn(0, 100); invalidate() }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val height = 8f * density
        val top = (h - height) / 2f
        track.set(0f, top, w.toFloat(), top + height)
        gradient = if (w > 0) LinearGradient(track.left, 0f, track.right, 0f,
            intArrayOf(0xFF32BA83.toInt(), 0xFF8D8994.toInt(), 0xFF458CE5.toInt()),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP) else null
        outline.strokeWidth = density
        markerOutline.strokeWidth = 3f * density
        marker.strokeWidth = density
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.shader = gradient
        paint.color = Color.WHITE
        canvas.drawRoundRect(track, track.height() / 2f, track.height() / 2f, paint)
        canvas.drawRoundRect(track, track.height() / 2f, track.height() / 2f, outline)
        val value = score ?: return
        val half = markerOutline.strokeWidth / 2f
        val x = (track.left + track.width() * (1f - value / 100f)).coerceIn(track.left + half, track.right - half)
        canvas.drawLine(x, track.top - 2f * density, x, track.bottom + 2f * density, markerOutline)
        canvas.drawLine(x, track.top - 2f * density, x, track.bottom + 2f * density, marker)
    }
}

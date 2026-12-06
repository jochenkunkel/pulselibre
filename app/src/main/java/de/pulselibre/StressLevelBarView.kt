package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * #1022: compact stress row inside the body profile card: heading with value and status word, below it a thin
 * scale with the four vendor ranges (0–25 · 26–50 · 51–75 · 76–100) and a marker. No own background or frame.
 */
internal class StressLevelBarView(
    context: Context,
    textColor: Int,
    secondaryColor: Int,
    iconColor: Int
) : LinearLayout(context) {
    private val value = TextView(context).apply {
        tag = "stress_level"
        textSize = 12f
        setTypeface(null, android.graphics.Typeface.BOLD)
        setTextColor(textColor)
        includeFontPadding = false
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val scale = StressScaleView(context).apply {
        tag = "stress_level_bar"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        orientation = VERTICAL
        tag = "stress_level_row"
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        val heading = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        heading.addView(PlIcon.view(context, PlIcon.STRESS, 16, iconColor), LayoutParams(dp(16), dp(16)).apply {
            marginEnd = dp(4)
        })
        heading.addView(TextView(context).apply {
            text = context.getString(R.string.dev_src_stress)
            textSize = 12f
            setTextColor(secondaryColor)
            includeFontPadding = false
            maxLines = 1
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(-2, -2))
        heading.addView(value, LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        addView(heading, LayoutParams(-1, -2))
        addView(scale, LayoutParams(-1, dp(10)).apply { topMargin = dp(3) })
        setStress(null)
    }

    /** A null or out-of-range reading stays visibly and accessibly unavailable; it never becomes zero. */
    fun setStress(measurement: Int?) {
        val range = measurement?.let(StressRanges::of)
        val valid = measurement?.takeIf { range != null }
        val word = range?.let { context.getString(statusText(it)) }
        value.text = if (valid != null && word != null) context.getString(R.string.main_stress_value_status, valid, word) else "–"
        contentDescription = if (valid != null && word != null)
            context.getString(R.string.main_stress_scale_accessibility_status, valid, word)
        else context.getString(R.string.main_stress_missing_accessibility)
        scale.setStress(valid)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        fun statusText(range: StressRanges.Range): Int = when (range) {
            StressRanges.Range.REST -> R.string.stress_range_rest
            StressRanges.Range.LOW -> R.string.stress_range_low
            StressRanges.Range.MEDIUM -> R.string.stress_range_medium
            StressRanges.Range.HIGH -> R.string.stress_range_high
        }
    }
}

/** Four range segments and the marker are drawn together so both always represent one reading. */
private class StressScaleView(context: Context) : View(context) {
    private val segment = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markerOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF241A36.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
    }
    private var stress: Int? = null
    private val density get() = resources.displayMetrics.density

    init { minimumWidth = (56 * density + 0.5f).toInt() }

    fun setStress(value: Int?) {
        stress = value?.takeIf { it in 0..100 }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val h = 5f * density
        val top = (height - h) / 2f
        val gap = 2f * density
        val w = width.toFloat()
        // segment widths follow the value ranges 0–25, 26–50, 51–75, 76–100
        COLORS.forEachIndexed { i, color ->
            segment.set(w * i / 4f + (if (i > 0) gap / 2f else 0f), top, w * (i + 1) / 4f - (if (i < 3) gap / 2f else 0f), top + h)
            paint.color = if (stress == null) 0x557F7889 else color
            canvas.drawRoundRect(segment, h / 2f, h / 2f, paint)
        }
        val level = stress ?: return
        markerOutlinePaint.strokeWidth = 3f * density
        markerPaint.strokeWidth = density
        val half = markerOutlinePaint.strokeWidth / 2f
        val x = (w * level / 100f).coerceIn(half, w - half)
        canvas.drawLine(x, 0f + half, x, height - half, markerOutlinePaint)
        canvas.drawLine(x, 0f + half, x, height - half, markerPaint)
    }

    companion object {
        /** Turquoise, green, amber, coral as asked in #1022. */
        val COLORS = intArrayOf(0xFF2BB5B0.toInt(), 0xFF4CAF50.toInt(), 0xFFF2B233.toInt(), 0xFFEF6A5B.toInt())
    }
}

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
import android.widget.LinearLayout
import android.widget.TextView

/** Compact, accessible 0–100 device-scale stress row for the body profile card. */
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
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val scale = StressScaleView(context).apply {
        tag = "stress_level_bar"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        tag = "stress_level_row"
        minimumHeight = dp(28)
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES

        addView(PlIcon.view(context, PlIcon.STRESS, 16, iconColor), LayoutParams(dp(16), dp(16)).apply {
            marginEnd = dp(4)
        })
        addView(TextView(context).apply {
            text = context.getString(R.string.dev_src_stress)
            textSize = 12f
            setTextColor(secondaryColor)
            includeFontPadding = false
            maxLines = 1
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(-2, -2))
        addView(value, LayoutParams(-2, -2).apply { marginStart = dp(5) })
        addView(scale, LayoutParams(0, dp(9), 1f).apply { marginStart = dp(10) })
        setStress(null)
    }

    /** A null or out-of-range reading stays visibly and accessibly unavailable; it never becomes zero. */
    fun setStress(measurement: Int?) {
        val valid = measurement?.takeIf { it in 0..100 }
        value.text = valid?.toString() ?: "–"
        contentDescription = valid?.let {
            context.getString(R.string.main_stress_scale_accessibility, it)
        } ?: context.getString(R.string.main_stress_missing_accessibility)
        scale.setStress(valid)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
}

/** Gradient track and position marker are drawn together so both always represent one reading. */
private class StressScaleView(context: Context) : View(context) {
    private val bounds = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x66FFFFFF
    }
    private val markerOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF241A36.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
    }
    private var stress: Int? = null
    private var gradient: Shader? = null
    private val density get() = resources.displayMetrics.density

    init {
        minimumWidth = (56 * density + 0.5f).toInt()
        contentDescription = null
    }

    fun setStress(value: Int?) {
        stress = value?.takeIf { it in 0..100 }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val height = 8f * density
        val top = (h - height) / 2f
        bounds.set(0f, top, w.toFloat(), top + height)
        gradient = if (w > 0) LinearGradient(
            bounds.left, 0f, bounds.right, 0f,
            intArrayOf(
                Color.rgb(45, 190, 133),
                Color.rgb(224, 202, 63),
                Color.rgb(240, 139, 57),
                Color.rgb(226, 77, 94)
            ),
            floatArrayOf(0f, 0.48f, 0.74f, 1f),
            Shader.TileMode.CLAMP
        ) else null
        trackPaint.shader = gradient
        outlinePaint.strokeWidth = density
        markerOutlinePaint.strokeWidth = 3f * density
        markerPaint.strokeWidth = density
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = bounds.height() / 2f
        if (stress == null) {
            trackPaint.shader = null
            trackPaint.color = 0x667F7889
        } else {
            trackPaint.shader = gradient
            trackPaint.color = Color.WHITE
        }
        canvas.drawRoundRect(bounds, radius, radius, trackPaint)
        canvas.drawRoundRect(bounds, radius, radius, outlinePaint)
        val level = stress ?: return
        val halfMarker = markerOutlinePaint.strokeWidth / 2f
        val x = (bounds.left + bounds.width() * (level / 100f))
            .coerceIn(bounds.left + halfMarker, bounds.right - halfMarker)
        canvas.drawLine(x, bounds.top - 2f * density, x, bounds.bottom + 2f * density, markerOutlinePaint)
        canvas.drawLine(x, bounds.top - 2f * density, x, bounds.bottom + 2f * density, markerPaint)
    }
}

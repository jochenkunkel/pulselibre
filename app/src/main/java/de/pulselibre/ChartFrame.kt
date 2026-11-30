package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** Shared coordinate system and rendering for time and distance charts. Data and gaps stay with the caller. */
internal class ChartFrame(context: Context, private val compact: Boolean = false, leftMarginDp: Float = 44f) {
    private val d = context.resources.displayMetrics.density
    private val palette = AppPalette.of(context)
    private val axisNumber = java.text.NumberFormat.getNumberInstance(context.displayLocale()).apply {
        maximumFractionDigits = 6
        isGroupingUsed = false
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.track; strokeWidth = d }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.muted
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, context.resources.displayMetrics)
    }
    val left = if (compact) 2 * d else leftMarginDp * d
    val rightMargin = if (compact) 2 * d else 8 * d
    val topMargin = if (compact) 3 * d else 10 * d
    val bottomMargin = if (compact) 4 * d else label.textSize + 12 * d

    fun plot(width: Int, height: Int) = RectF(left, topMargin, width - rightMargin, height - bottomMargin)
    fun number(value: Double): String = axisNumber.format(value)

    fun horizontal(canvas: Canvas, plot: RectF, ticks: List<Double>, y: (Double) -> Float, format: (Double) -> String) {
        if (plot.width() <= 0 || plot.height() <= 0) return
        label.textAlign = Paint.Align.RIGHT
        ticks.forEach { value ->
            val p = y(value)
            if (p < plot.top - 0.5f || p > plot.bottom + 0.5f) return@forEach
            canvas.drawLine(plot.left, p, plot.right, p, grid)
            if (!compact) canvas.drawText(format(value), plot.left - 4 * d, p - (label.ascent() + label.descent()) / 2, label)
        }
    }

    fun xAxis(canvas: Canvas, plot: RectF, ticks: List<Pair<Float, String>>, baseline: Float = plot.bottom + label.textSize + 4 * d) {
        if (plot.width() <= 0 || compact) return
        var previousRight = Float.NEGATIVE_INFINITY
        ticks.sortedBy { it.first }.forEach { (position, value) ->
            val w = label.measureText(value)
            if (w > plot.width()) return@forEach
            val center = position.coerceIn(plot.left + w / 2, plot.right - w / 2)
            if (center - w / 2 < previousRight + 4 * d) return@forEach
            label.textAlign = Paint.Align.CENTER
            canvas.drawText(value, center, baseline, label)
            previousRight = center + w / 2
        }
    }

    fun crosshair(canvas: Canvas, plot: RectF, x: Float) {
        if (x !in plot.left..plot.right) return
        val old = grid.color
        grid.color = palette.ink
        canvas.drawLine(x, plot.top, x, plot.bottom, grid)
        grid.color = old
    }

    fun marker(canvas: Canvas, plot: RectF, x: Float, y: Float, value: String, markerColor: Int) {
        if (plot.width() <= 0 || plot.height() <= 0 || x !in plot.left..plot.right) return
        crosshair(canvas, plot, x)
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = markerColor }
        canvas.drawCircle(x, y, 4 * d, dot)
        markerLabel(canvas, plot, x, value)
    }

    fun markerLabel(canvas: Canvas, plot: RectF, x: Float, value: String) {
        if (plot.width() < 8 * d || x !in plot.left..plot.right) return
        label.textAlign = Paint.Align.CENTER
        val available = (plot.width() - 8 * d).coerceAtLeast(0f)
        val shown = android.text.TextUtils.ellipsize(value, android.text.TextPaint(label), available, android.text.TextUtils.TruncateAt.END).toString()
        val half = label.measureText(shown) / 2 + 4 * d
        val center = x.coerceIn(plot.left + half, maxOf(plot.left + half, plot.right - half))
        val dot = Paint().apply { color = palette.card }
        canvas.drawRect(center - half, plot.top, center + half, plot.top + label.textSize + 6 * d, dot)
        label.color = palette.ink
        canvas.drawText(shown, center, plot.top - label.ascent() + 2 * d, label)
        label.color = palette.muted
    }

    companion object {
        fun niceStep(raw: Double): Double {
            if (!raw.isFinite() || raw <= 0) return 1.0
            val magnitude = 10.0.pow(floor(log10(raw.coerceAtLeast(1e-6))))
            return listOf(1.0, 2.0, 2.5, 5.0, 10.0).firstOrNull { it * magnitude >= raw }?.times(magnitude) ?: raw
        }

        fun ticks(min: Double, max: Double, minimumStep: Double = 0.0): List<Double> {
            if (!min.isFinite() || !max.isFinite() || max <= min) return emptyList()
            val step = niceStep(maxOf((max - min) / 4, minimumStep))
            val first = ceil(min / step)
            val last = floor(max / step + 1e-9)
            return (0..(last - first).toInt().coerceIn(0, 10)).map { (first + it) * step }.filter { it <= max + 1e-9 }
        }

        fun fractionAt(x: Float, left: Float, right: Float): Float =
            if (right <= left) 0f else ((x - left) / (right - left)).coerceIn(0f, 1f)
    }
}

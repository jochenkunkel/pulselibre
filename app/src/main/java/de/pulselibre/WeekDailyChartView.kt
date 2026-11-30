package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** Seven complete local days. Missing values are hatched gaps, never zero or interpolated. */
internal class WeekDailyChartView(context: Context) : View(context) {
    private val palette = AppPalette.of(context)
    private val density = resources.displayMetrics.density
    private val frame = ChartFrame(context)
    private val gapStyle = ChartGaps.Style(palette.muted, density)
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.indicator }
    private val dateFormat = DateTimeFormatter.ofPattern(
        android.text.format.DateFormat.getBestDateTimePattern(context.displayLocale(), "dM"), context.displayLocale())
    private var points: List<Pair<LocalDate, Double?>> = emptyList()
    private var selected = -1
    private var unit = ""

    init { tag = "week_daily_chart"; isFocusable = true }

    fun show(values: Map<LocalDate, Double>, today: LocalDate, valueUnit: String = "") {
        unit = valueUnit
        points = WeekSummary.dailySeries(values, today)
        selected = -1
        contentDescription = points.joinToString(", ") { (day, value) ->
            "${day.format(dateFormat)}: ${value?.let { frame.number(it) + if (unit.isEmpty()) "" else " $unit" } ?: context.getString(R.string.tl_no_data)}"
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (126 * density).toInt())

    override fun onDraw(canvas: Canvas) {
        val plot = frame.plot(width, height)
        if (plot.width() <= 0 || plot.height() <= 0 || points.isEmpty()) return
        if (points.all { it.second == null }) {
            ChartGaps.draw(canvas, plot.left, plot.top, plot.right, plot.bottom, gapStyle,
                context.getString(R.string.tl_no_data))
            frame.xAxis(canvas, plot, listOf(
                plot.left to points.first().first.format(dateFormat),
                plot.right to points.last().first.format(dateFormat)))
            return
        }
        val max = (points.mapNotNull { it.second }.maxOrNull() ?: 0.0).coerceAtLeast(1.0) * 1.1
        fun y(value: Double) = (plot.bottom - plot.height() * value / max).toFloat()
        frame.horizontal(canvas, plot, ChartFrame.ticks(0.0, max), ::y, frame::number)
        val count = points.size
        val cell = plot.width() / count
        points.forEachIndexed { index, (_, value) ->
            val left = plot.left + index * cell
            val right = left + cell
            if (value == null) {
                ChartGaps.draw(canvas, left, plot.top, right, plot.bottom, gapStyle)
            } else {
                val inset = cell * 0.2f
                canvas.drawRoundRect(left + inset, y(value), right - inset, plot.bottom,
                    2 * density, 2 * density, bar)
                if (value == 0.0) canvas.drawCircle((left + right) / 2f, plot.bottom - density,
                    2 * density, bar)
            }
        }
        frame.xAxis(canvas, plot, listOf(
            (plot.left + cell / 2f) to points.first().first.format(dateFormat),
            (plot.right - cell / 2f) to points.last().first.format(dateFormat)))
        if (selected in points.indices) {
            val x = plot.left + (selected + 0.5f) * cell
            val value = points[selected].second
            frame.crosshair(canvas, plot, x)
            frame.markerLabel(canvas, plot, x, points[selected].first.format(dateFormat) + " · " +
                (value?.let { frame.number(it) + if (unit.isEmpty()) "" else " $unit" } ?: context.getString(R.string.tl_no_data)))
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val plot = frame.plot(width, height)
                if (points.isEmpty() || plot.width() <= 0) return false
                selected = (ChartFrame.fractionAt(event.x, plot.left, plot.right) * points.size)
                    .toInt().coerceIn(0, points.lastIndex)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> { performClick(); return true }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()
}

package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View

/**
 * 24-hour sparkline of a tile: hourly values, a "now" marker on the current hour. Hours without data up to now are drawn
 * as hatched "no data" boxes (ChartGaps). Touch selects an actual hour; the surrounding tile carries the summary.
 */
internal class SparkView(context: Context, private val color: Int, private val track: Int, private val unit: String = "") : View(context) {
    private val d = resources.displayMetrics.density
    private val frame = ChartFrame(context, compact = true)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val gaps = ChartGaps.Style(track, resources.displayMetrics.density)
    private var values: List<Double?> = emptyList()
    private var nowHour = -1
    private var selectedHour: Int? = null

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

    fun show(hourly: List<Double?>, currentHour: Int) {
        values = hourly; nowHour = currentHour; selectedHour = null
        contentDescription = hourly.indices.filter { hourly[it] != null }.joinToString(" · ") { description(it) }
        invalidate()
    }

    private fun description(hour: Int): String = "%02d:00".format(hour) + " · " +
        (values[hour]?.let { frame.number(it) + if (unit.isBlank()) "" else " $unit" } ?: context.getString(R.string.tl_no_data))

    override fun onDraw(canvas: Canvas) {
        val present = values.filterNotNull()
        val plot = frame.plot(width, height)
        if (plot.width() <= 0 || plot.height() <= 0) return
        val w = plot.width(); val h = height.toFloat()
        grid.color = track; grid.strokeWidth = d
        canvas.drawLine(plot.left, plot.bottom, plot.right, plot.bottom, grid)
        if (present.isEmpty() || values.size < 2) return
        val lo = present.min(); val hi = present.max()
        val span = (hi - lo).takeIf { it > 1e-9 } ?: 1.0
        val padTop = plot.top; val padBottom = h - plot.bottom
        fun x(i: Int) = plot.left + i * (w / (values.size - 1))
        fun y(v: Double) = (h - padBottom - ((v - lo) / span).toFloat() * (h - padTop - padBottom))
        frame.horizontal(canvas, plot, ChartFrame.ticks(lo, hi), ::y) { "" }
        // no-data hours (up to the current hour) as hatched boxes behind the line; the future stays empty
        val last = if (nowHour in values.indices) nowHour else values.lastIndex
        val first = values.indexOfFirst { it != null }
        ChartGaps.missingRuns(values, last).filter { it.first > first }.forEach { run ->
            ChartGaps.draw(canvas, x(run.first - 1), padTop, x((run.last + 1).coerceAtMost(last)), h - padBottom, gaps)
        }
        line.color = color; line.strokeWidth = 2f * d
        fill.color = color; fill.alpha = 38
        var segment: MutableList<Int> = mutableListOf()
        fun flush() {
            if (segment.size >= 2) {
                path.reset(); path.moveTo(x(segment[0]), y(values[segment[0]]!!))
                for (k in 1 until segment.size) path.lineTo(x(segment[k]), y(values[segment[k]]!!))
                canvas.drawPath(path, line)
                path.lineTo(x(segment.last()), h - padBottom); path.lineTo(x(segment[0]), h - padBottom); path.close()
                canvas.drawPath(path, fill)
            } else if (segment.size == 1) { line.style = Paint.Style.FILL; canvas.drawCircle(x(segment[0]), y(values[segment[0]]!!), 2.2f * d, line); line.style = Paint.Style.STROKE }
            segment = mutableListOf()
        }
        values.forEachIndexed { i, v -> if (v == null) flush() else segment.add(i) }
        flush()
        if (nowHour in values.indices) { // marker of the current hour
            grid.color = color; grid.alpha = 120
            canvas.drawLine(x(nowHour), padTop, x(nowHour), h - padBottom, grid)
            grid.alpha = 255
        }
        selectedHour?.let { hour ->
            val value = values[hour]
            if (value != null) frame.marker(canvas, plot, x(hour), y(value), description(hour), color)
            else { frame.crosshair(canvas, plot, x(hour)); frame.markerLabel(canvas, plot, x(hour), description(hour)) }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (values.size < 2) return false
                val plot = frame.plot(width, height)
                val hour = kotlin.math.round(ChartFrame.fractionAt(event.x, plot.left, plot.right) * values.lastIndex).toInt()
                selectedHour = hour
                contentDescription = description(hour)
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

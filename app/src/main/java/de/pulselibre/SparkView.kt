package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * 24-hour sparkline of a tile: hourly values, a "now" marker on the current hour. Hours without data up to now are drawn
 * as hatched "no data" boxes (ChartGaps; band not worn, charging, recording off). Decorative (the text carries the data).
 */
internal class SparkView(context: Context, private val color: Int, private val track: Int) : View(context) {
    private val d = resources.displayMetrics.density
    private val frame = ChartFrame(context, compact = true)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val gaps = ChartGaps.Style(track, resources.displayMetrics.density)
    private var values: List<Double?> = emptyList()
    private var nowHour = -1

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun show(hourly: List<Double?>, currentHour: Int) { values = hourly; nowHour = currentHour; invalidate() }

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
    }
}

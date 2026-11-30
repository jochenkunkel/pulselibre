package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.MotionEvent
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Chart of the [RestingPulseHero.Model]: daily points; a line only between consecutive valid days (never across a gap),
 * translucent area under each run, dashed line for the previous period's median. No smoothing across missing days.
 */
internal class RestingPulseChartView(context: Context) : View(context) {
    private val palette = AppPalette.of(context)
    private val d = resources.displayMetrics.density
    private val frame = ChartFrame(context)
    private var model: RestingPulseHero.Model? = null
    private var selectedDay: Int? = null
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f * d; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val area = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.4f * d; pathEffect = DashPathEffect(floatArrayOf(6 * d, 5 * d), 0f) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10.5f * d }
    private val dateFormat = DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(context.displayLocale(), "dM"), context.displayLocale())

    init { tag = "resting_pulse_chart" }

    fun show(value: RestingPulseHero.Model) {
        model = value
        selectedDay = null
        contentDescription = value.description()
        invalidate()
    }

    private val gapStyle by lazy { ChartGaps.Style(palette.muted, d) }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), (150 * d).toInt())

    override fun onDraw(canvas: Canvas) {
        val m = model ?: return
        val plot = frame.plot(width, height)
        if (plot.width() <= 0 || plot.height() <= 0) return
        val left = plot.left; val right = plot.right; val top = plot.top; val bottom = plot.bottom
        label.color = palette.muted
        if (m.points.isEmpty()) {
            label.textAlign = Paint.Align.CENTER
            canvas.drawText(context.getString(R.string.tr_rest_chart_none), width / 2f, height / 2f, label)
            return
        }
        val values = m.points.map { it.bpm } + listOfNotNull(m.baselineBpm)
        var lo = values.min(); var hi = values.max()
        if (hi - lo < 6) { val mid = (hi + lo) / 2; lo = mid - 3; hi = mid + 3 }
        val pad = (hi - lo) * 0.12; lo -= pad; hi += pad
        fun x(i: Int) = left + (right - left) * (i + 0.5f) / m.windowDays
        fun y(v: Double) = (bottom - (bottom - top) * ((v - lo) / (hi - lo))).toFloat()
        frame.horizontal(canvas, plot, ChartFrame.ticks(lo, hi, 1.0), ::y) { it.toInt().toString() }
        frame.xAxis(canvas, plot, listOf(left to m.firstDay.format(dateFormat), right to m.lastDay.format(dateFormat)))
        m.baselineBpm?.let { b ->
            dash.color = palette.muted
            canvas.drawLine(left, y(b), right, y(b), dash)
        }
        // owner 29.11.: days without a resting-pulse value as hatched "no data" boxes (ChartGaps)
        val present = m.points.map { it.dayIndex }.toSet()
        val daily = (0 until m.windowDays).map { if (it in present) 0.0 else null }
        ChartGaps.missingRuns(daily).forEach { run ->
            ChartGaps.draw(canvas, left + (right - left) * run.first / m.windowDays, top,
                left + (right - left) * (run.last + 1) / m.windowDays, bottom, gapStyle)
        }
        line.color = palette.pulse
        area.color = (palette.pulse and 0x00FFFFFF) or 0x33000000
        dot.color = palette.pulse
        m.segments.forEach { seg ->
            if (seg.size >= 2) {
                val path = Path(); val fill = Path()
                seg.forEachIndexed { i, p -> if (i == 0) { path.moveTo(x(p.dayIndex), y(p.bpm)); fill.moveTo(x(p.dayIndex), bottom); fill.lineTo(x(p.dayIndex), y(p.bpm)) }
                    else { path.lineTo(x(p.dayIndex), y(p.bpm)); fill.lineTo(x(p.dayIndex), y(p.bpm)) } }
                fill.lineTo(x(seg.last().dayIndex), bottom); fill.close()
                canvas.drawPath(fill, area); canvas.drawPath(path, line)
            }
        }
        val r = if (m.windowDays > 30) 1.8f * d else 3f * d
        m.points.forEach { canvas.drawCircle(x(it.dayIndex), y(it.bpm), r, dot) }
        selectedDay?.let { day ->
            val point = m.points.firstOrNull { it.dayIndex == day }
            if (point != null) frame.marker(canvas, plot, x(day), y(point.bpm), "${point.date.format(dateFormat)} · ${point.bpm} bpm", palette.pulse)
            else {
                frame.crosshair(canvas, plot, x(day))
                frame.markerLabel(canvas, plot, x(day), context.getString(R.string.tl_no_data))
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val m = model ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val plot = frame.plot(width, height)
                if (plot.width() <= 0 || m.windowDays <= 0) return false
                val day = (ChartFrame.fractionAt(event.x, plot.left, plot.right) * m.windowDays).toInt().coerceIn(0, m.windowDays - 1)
                selectedDay = day
                val point = m.points.firstOrNull { it.dayIndex == day }
                contentDescription = m.firstDay.plusDays(day.toLong()).format(dateFormat) + " · " +
                    (point?.let { "${it.bpm} bpm" } ?: context.getString(R.string.tl_no_data))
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

package de.pulselibre.activities

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import de.pulselibre.AppPalette
import de.pulselibre.ChartFrame
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.floor

/** One normalized time-series; original values are retained for labels and touch readouts. */
object ActivityMultiProfile {
    data class Point(val minute: Double, val value: Double, val run: Int)
    data class Series(val label: String, val unit: String, val color: Int, val points: List<Point>) {
        /** Locale-independent selection key; labels may change when the app language changes. */
        val key: String get() = unit
        val low = points.minOfOrNull { it.value } ?: 0.0
        val high = points.maxOfOrNull { it.value } ?: 1.0
        /** Independent real-unit scale; the normalized plot coordinate is never presented to the user. */
        val axis: Axis? = if (points.isEmpty()) null else axisFor(unit, low, high)
        fun normalized(v: Double) = axis?.let { ((v - it.min) / (it.max - it.min) * 100).coerceIn(0.0, 100.0) } ?: 0.0
        fun denormalized(v: Double) = axis?.let { it.min + v / 100 * (it.max - it.min) } ?: Double.NaN
        fun format(v: Double) = if (unit == "bpm" && v == floor(v)) v.toInt().toString() else String.format(java.util.Locale.getDefault(), "%.1f", v)
        fun range() = "${format(low)}–${format(high)} $unit"
    }
    data class Axis(val min: Double, val max: Double) {
        val ticks get() = (0..4).map { min + (max - min) * it / 4 }
    }
    fun axisFor(unit: String, low: Double, high: Double): Axis {
        if (unit == "km/h") {
            val step = ChartFrame.niceStep(max(high, 1.0) / 4)
            return Axis(0.0, step * 4)
        }
        val padding = max((high - low) * 0.05, 0.5)
        val lower = (low - padding).coerceAtLeast(0.0)
        val upper = if (unit == "%") (high + padding).coerceAtMost(100.0) else high + padding
        var step = ChartFrame.niceStep(max((upper - lower) / 4, 1.0))
        var min = floor(lower / step) * step
        while (min + 4 * step < upper) {
            step = ChartFrame.niceStep(step * 1.01)
            min = floor(lower / step) * step
        }
        if (unit == "%" && min + 4 * step > 100.0) {
            min = (100.0 - 4 * step).coerceAtLeast(0.0)
            return Axis(min, 100.0)
        }
        return Axis(min, min + 4 * step)
    }
    fun measurements(rows: List<Pair<Long, Double>>, start: Long, end: Long, min: Double, max: Double): List<Point> {
        var run = 0; var previous = -1L
        return rows.sortedBy { it.first }.mapNotNull { (time, value) ->
            if (time !in start..end || !value.isFinite() || value !in min..max) return@mapNotNull null
            if (previous >= 0 && time - previous > 60_000) run++
            previous = time
            Point((time - start) / 60_000.0, value, run)
        }
    }
}

@SuppressLint("ViewConstructor")
class MultiProfileChartView(context: Context, private val series: List<ActivityMultiProfile.Series>,
    private val endMinute: Double, private val onSelection: (String) -> Unit) : View(context) {
    private val d = resources.displayMetrics.density
    private val frame = ChartFrame(context)
    private val palette = AppPalette.of(context)
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 10f, resources.displayMetrics)
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.track; strokeWidth = d }
    private val visible = series.filter { it.axis != null }
    private fun axisWidth(s: ActivityMultiProfile.Series): Float =
        maxOf(axisPaint.measureText(s.unit), s.axis!!.ticks.maxOf { axisPaint.measureText(s.format(it)) }) + 8 * d
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * d; strokeJoin = Paint.Join.ROUND }
    private var selectedMinute: Double? = null
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (190 * d).toInt())
    private val left get() = 4 * d + visible.filterIndexed { i, _ -> i != 1 }.sumOf { axisWidth(it).toDouble() }.toFloat()
    private val right get() = width - 4 * d - (visible.getOrNull(1)?.let(::axisWidth) ?: 0f)
    private val bottom get() = height - frame.bottomMargin
    private val top get() = maxOf(frame.topMargin, axisPaint.textSize * 2 + 5 * d)
    private fun x(v: Double) = (left + v / endMinute.coerceAtLeast(0.01) * (right - left)).toFloat()
    private fun y(v: Double) = (bottom - v / 100 * (bottom - top)).toFloat()
    override fun onDraw(canvas: Canvas) {
        if (visible.isEmpty()) return
        val plot = RectF(left, top, right, bottom)
        if (plot.width() <= 0 || plot.height() <= 0) return
        val fractions = listOf(0.0, 25.0, 50.0, 75.0, 100.0)
        fractions.forEach { canvas.drawLine(left, y(it), right, y(it), grid) }
        visible.forEachIndexed { index, s ->
            val labelX = when (index) {
                1 -> right + 4 * d
                2 -> left - axisWidth(visible[0]) - 4 * d
                else -> left - 4 * d
            }
            axisPaint.color = s.color
            axisPaint.textAlign = if (index == 1) Paint.Align.LEFT else Paint.Align.RIGHT
            canvas.drawText(s.unit, labelX, top - axisPaint.textSize, axisPaint)
            fractions.forEach { tick ->
                canvas.drawText(s.format(s.denormalized(tick)), labelX, y(tick) - (axisPaint.ascent() + axisPaint.descent()) / 2, axisPaint)
            }
        }
        frame.xAxis(canvas, plot, ChartFrame.ticks(0.0, endMinute.coerceAtLeast(1.0)).map { x(it) to "${it.toInt()} min" })
        for (s in visible) {
            line.color = s.color
            for (run in s.points.groupBy { it.run }.values) {
                if (run.size == 1) {
                    val p = run.first()
                    canvas.drawCircle(x(p.minute), y(s.normalized(p.value)), 2.5f * d, line)
                    continue
                }
                val path = Path()
                run.forEachIndexed { index, p ->
                    if (index == 0) path.moveTo(x(p.minute), y(s.normalized(p.value)))
                    else path.lineTo(x(p.minute), y(s.normalized(p.value)))
                }
                canvas.drawPath(path, line)
            }
        }
        selectedMinute?.let { frame.crosshair(canvas, plot, x(it)) }
    }
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (visible.isEmpty() || right <= left) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                val minute = ((event.x - left) / (right - left).coerceAtLeast(1f)).coerceIn(0f, 1f).toDouble() * endMinute
                selectedMinute = minute
                val values = visible.joinToString(" · ") { s ->
                    val nearest = s.points.minByOrNull { abs(it.minute - minute) }?.takeIf { abs(it.minute - minute) <= 0.5 }
                    "${s.label}: ${nearest?.let { s.format(it.value) + " " + s.unit } ?: "–"}"
                }
                val msg = String.format(java.util.Locale.getDefault(), "%.1f min · %s", minute, values)
                contentDescription = msg; onSelection(msg); invalidate(); return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
    override fun performClick(): Boolean = super.performClick()
}

class MultiProfilePanel(context: Context, private val available: List<ActivityMultiProfile.Series>, private val endMinute: Double,
    private val activityKeys: List<String>) : LinearLayout(context) {
    private val palette = AppPalette.of(context)
    private val enabled = mutableSetOf<String>()
    private val prefs = context.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE)
    private val buttons = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val legend = TextView(context).apply { textSize = 12f; setTextColor(palette.muted) }
    private val readout = TextView(context).apply { textSize = 12f; setTextColor(palette.ink) }
    private val chartHolder = LinearLayout(context).apply { orientation = VERTICAL }
    init {
        orientation = VERTICAL
        require(activityKeys.isNotEmpty())
        val saved = activityKeys.firstNotNullOfOrNull { prefs.getStringSet(it, null) }
        available.filter { it.points.isNotEmpty() && saved?.contains(it.key) == true }.forEach { enabled.add(it.key) }
        if (enabled.isEmpty()) available.firstOrNull { it.points.isNotEmpty() }?.let { enabled.add(it.key) }
        available.forEach { s ->
            buttons.addView(TextView(context).apply {
                text = s.label; textSize = 12f; setPadding(8, 12, 8, 12)
                tag = "multi_toggle_${s.key}"
                if (s.points.isNotEmpty()) setOnClickListener {
                    if (s.key in enabled) { if (enabled.size > 1) enabled.remove(s.key) }
                    else enabled.add(s.key)
                    prefs.edit().putStringSet(activityKeys.first(), enabled.toSet()).apply()
                    refresh()
                }
                isClickable = s.points.isNotEmpty(); isFocusable = s.points.isNotEmpty(); isEnabled = s.points.isNotEmpty()
            }, LayoutParams(0, -2, 1f))
        }
        addView(buttons); addView(legend); addView(chartHolder); addView(readout)
        refresh()
    }
    private fun refresh() {
        available.forEachIndexed { i, s ->
            (buttons.getChildAt(i) as TextView).apply {
                setTextColor(if (s.key in enabled) s.color else palette.muted)
                alpha = if (s.points.isEmpty()) 0.3f else if (s.key in enabled) 1f else 0.55f
            }
        }
        val active = available.filter { it.key in enabled && it.points.isNotEmpty() }
        legend.text = active.joinToString(" · ") { "${it.label}: ${it.range()}" }
        chartHolder.removeAllViews()
        readout.text = ""
        if (active.isNotEmpty()) chartHolder.addView(MultiProfileChartView(context, active, endMinute) { readout.text = it }, LayoutParams(-1, -2))
    }
}

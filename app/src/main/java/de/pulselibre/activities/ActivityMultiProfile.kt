package de.pulselibre.activities

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import de.pulselibre.AppPalette
import de.pulselibre.ChartFrame
import kotlin.math.abs
import kotlin.math.max

/** One normalized time-series; original values are retained for labels and touch readouts. */
object ActivityMultiProfile {
    data class Point(val minute: Double, val value: Double, val run: Int)
    data class Series(val label: String, val unit: String, val color: Int, val points: List<Point>) {
        /** Locale-independent selection key; labels may change when the app language changes. */
        val key: String get() = unit
        val low = points.minOfOrNull { it.value } ?: 0.0
        val high = points.maxOfOrNull { it.value } ?: 1.0
        private val span = max(high - low, if (unit == "%") 1.0 else 2.0)
        fun normalized(v: Double) = ((v - (low + high - span) / 2) / span * 90 + 5).coerceIn(0.0, 100.0)
        fun denormalized(v: Double) = (v - 5) / 90 * span + (low + high - span) / 2
        fun format(v: Double) = if (unit == "bpm") v.toInt().toString() else String.format(java.util.Locale.getDefault(), "%.1f", v)
        fun range() = "${format(low)}–${format(high)} $unit"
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
    private val frame = ChartFrame(context, leftMarginDp = 46f)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * d; strokeJoin = Paint.Join.ROUND }
    private var selectedMinute: Double? = null
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (190 * d).toInt())
    private val left get() = frame.left
    private val right get() = width - frame.rightMargin
    private val bottom get() = height - frame.bottomMargin
    private val top get() = frame.topMargin
    private fun x(v: Double) = (left + v / endMinute.coerceAtLeast(0.01) * (right - left)).toFloat()
    private val single = series.size == 1
    private val only = series.firstOrNull()
    private fun y(v: Double) = (bottom - v / 100 * (bottom - top)).toFloat()
    override fun onDraw(canvas: Canvas) {
        val plot = frame.plot(width, height)
        if (plot.width() <= 0 || plot.height() <= 0) return
        frame.horizontal(canvas, plot, listOf(0.0, 25.0, 50.0, 75.0, 100.0), ::y) { tick ->
            if (single && only != null) only.format(only.denormalized(tick)) else "${tick.toInt()}"
        }
        frame.xAxis(canvas, plot, ChartFrame.ticks(0.0, endMinute.coerceAtLeast(1.0)).map { x(it) to "${it.toInt()} min" })
        for (s in series) {
            line.color = s.color
            for (run in s.points.groupBy { it.run }.values) {
                if (run.size < 2) continue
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
                parent?.requestDisallowInterceptTouchEvent(true)
                val minute = ((event.x - left) / (right - left).coerceAtLeast(1f)).coerceIn(0f, 1f).toDouble() * endMinute
                selectedMinute = minute
                val values = series.joinToString(" · ") { s ->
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
    private val activityKey: String) : LinearLayout(context) {
    private val palette = AppPalette.of(context)
    private val enabled = mutableSetOf<String>()
    private val prefs = context.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE)
    private val buttons = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val legend = TextView(context).apply { textSize = 12f; setTextColor(palette.muted) }
    private val readout = TextView(context).apply { textSize = 12f; setTextColor(palette.ink) }
    private val chartHolder = LinearLayout(context).apply { orientation = VERTICAL }
    init {
        orientation = VERTICAL
        val saved = prefs.getStringSet(activityKey, null)
        available.filter { it.points.isNotEmpty() && saved?.contains(it.key) == true }.forEach { enabled.add(it.key) }
        if (enabled.isEmpty()) available.firstOrNull { it.points.isNotEmpty() }?.let { enabled.add(it.key) }
        available.forEach { s ->
            buttons.addView(TextView(context).apply {
                text = s.label; textSize = 12f; setPadding(8, 12, 8, 12)
                isClickable = s.points.isNotEmpty(); isFocusable = s.points.isNotEmpty(); tag = "multi_toggle_${s.key}"
                setOnClickListener {
                    if (s.key in enabled) { if (enabled.size > 1) enabled.remove(s.key) }
                    else enabled.add(s.key)
                    prefs.edit().putStringSet(activityKey, enabled.toSet()).apply()
                    refresh()
                }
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
        val active = available.filter { it.key in enabled }
        legend.text = active.joinToString(" · ") { "${it.label}: ${it.range()}" }
        chartHolder.removeAllViews()
        chartHolder.addView(MultiProfileChartView(context, active, endMinute) { readout.text = it }, LayoutParams(-1, -2))
    }
}

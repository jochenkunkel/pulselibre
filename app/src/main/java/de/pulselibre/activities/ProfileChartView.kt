package de.pulselibre.activities

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import de.pulselibre.ChartFrame
import kotlin.math.ceil
import kotlin.math.floor

/**
 * #809: one profile curve (speed: orange, faster on top; elevation: green) with fine horizontal grid lines, axis labels and
 * a touch marker. Each run of samples is drawn on its own, so gaps stay open. [marker] formats the touched sample.
 */
@SuppressLint("ViewConstructor")
class ProfileChartView(
    context: Context,
    private val samples: List<ActivityProfiles.Sample>,
    private val curveColor: Int,
    private val zeroBased: Boolean,
    private val yLabel: (Double) -> String,
    private val xLabel: (Double) -> String,
    private val marker: (ActivityProfiles.Sample) -> String,
    description: String
) : View(context) {
    private val d = resources.displayMetrics.density
    private val frame = ChartFrame(context, leftMarginDp = if (zeroBased) 66f else 44f)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * d; this.color = curveColor; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = (curveColor and 0x00FFFFFF) or 0x33000000 }
    private var touched: ActivityProfiles.Sample? = null
    private var touchedGap: Double? = null

    private val xMin = samples.minOf { it.x }; private val xMax = samples.maxOf { it.x }.let { if (it - xMin < 1e-6) xMin + 1 else it }
    private val yLo: Double; private val yHi: Double
    init {
        contentDescription = description
        // 2..98 % of the values so one remaining spike cannot squash the curve; nice rounded bounds
        val ys = samples.filterNot { it.stopped }.map { it.y }.sorted().ifEmpty { listOf(0.0) }
        if (zeroBased) {
            // Speed has a true zero and increases upwards. Do not clip validated peak speeds.
            yLo = 0.0
            val hi = ys.last().coerceAtLeast(1.0)
            val step = ChartFrame.niceStep(hi / 4)
            yHi = ceil(hi / step) * step
        } else {
            var lo = ys[(ys.size * 0.02).toInt()]; var hi = ys[(ys.size * 0.98).toInt().coerceAtMost(ys.size - 1)]
            if (hi - lo < 1) { lo -= 5; hi += 5 }
            val step = ChartFrame.niceStep((hi - lo) / 4)
            yLo = floor(lo / step) * step; yHi = ceil(hi / step) * step
        }
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (170 * d).toInt())

    private val left get() = frame.left
    private val right get() = width - frame.rightMargin
    private val top get() = frame.topMargin
    private val bottom get() = height - frame.bottomMargin
    private fun px(x: Double) = (left + (x - xMin) / (xMax - xMin) * (right - left)).toFloat()
    private fun py(y: Double): Float {
        if (y == ActivityProfiles.STOPPED) return bottom - line.strokeWidth // standstill: zero line just above the axis, visible
        val f = ((y.coerceIn(yLo, yHi) - yLo) / (yHi - yLo))
        return (bottom - f * (bottom - top)).toFloat()
    }

    override fun onDraw(canvas: Canvas) {
        val plot = frame.plot(width, height)
        if (plot.width() <= 0 || plot.height() <= 0) return
        frame.horizontal(canvas, plot, ChartFrame.ticks(yLo, yHi), ::py, yLabel)
        frame.xAxis(canvas, plot, ChartFrame.ticks(xMin, xMax).map { px(it) to xLabel(it) })
        // the fill goes to the lower edge: zero for speed, the ground for elevation
        samples.groupBy { it.run }.values.forEach { r ->
            if (r.size < 2) return@forEach
            val path = Path(); val area = Path()
            // owner 29.11.: moving and standing still are separate pieces – no vertical spikes down to the zero line
            r.forEachIndexed { i, s ->
                val jump = i > 0 && r[i - 1].stopped != s.stopped
                if (i == 0 || jump) path.moveTo(px(s.x), py(s.y)) else path.lineTo(px(s.x), py(s.y))
                if (i == 0) area.moveTo(px(s.x), bottom)
                if (jump) area.lineTo(px(s.x), bottom) // the fill drops straight down at a stop, no slanted edge
                area.lineTo(px(s.x), py(s.y))
            }
            area.lineTo(px(r.last().x), bottom); area.close()
            canvas.drawPath(area, fill); canvas.drawPath(path, line)
        }
        touched?.let { s ->
            val sx = px(s.x); val sy = py(s.y)
            frame.marker(canvas, plot, sx, sy, marker(s), curveColor)
        }
        touchedGap?.let { x ->
            frame.crosshair(canvas, plot, px(x))
            frame.markerLabel(canvas, plot, px(x), "${xLabel(x)} · ${context.getString(de.pulselibre.R.string.tl_no_data)}")
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val x = xMin + ChartFrame.fractionAt(e.x, left, right) * (xMax - xMin)
                val before = samples.lastOrNull { it.x <= x }
                val after = samples.firstOrNull { it.x >= x }
                if (before != null && after != null && before.run != after.run && x > before.x && x < after.x) {
                    touched = null; touchedGap = x
                    contentDescription = "${xLabel(x)} · ${context.getString(de.pulselibre.R.string.tl_no_data)}"
                } else {
                    touchedGap = null
                    touched = samples.minByOrNull { kotlin.math.abs(it.x - x) }
                    touched?.let { contentDescription = marker(it) }
                }
                invalidate(); return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { parent?.requestDisallowInterceptTouchEvent(false); if (e.actionMasked == MotionEvent.ACTION_UP) performClick(); return true }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean = super.performClick()
}

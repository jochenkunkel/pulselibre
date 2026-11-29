package de.pulselibre.activities

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import de.pulselibre.AppPalette
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * #809: one profile curve (pace: orange, faster on top; elevation: green) with fine horizontal grid lines, axis labels and
 * a touch marker. Each run of samples is drawn on its own, so gaps stay open. [marker] formats the touched sample.
 */
@SuppressLint("ViewConstructor")
class ProfileChartView(
    context: Context,
    private val samples: List<ActivityProfiles.Sample>,
    private val curveColor: Int,
    private val invertY: Boolean,
    private val yLabel: (Double) -> String,
    private val xLabel: (Double) -> String,
    private val marker: (ActivityProfiles.Sample) -> String,
    description: String
) : View(context) {
    private val palette = AppPalette.of(context)
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * d; this.color = curveColor; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = (curveColor and 0x00FFFFFF) or 0x33000000 }
    private val grid = Paint().apply { strokeWidth = 1f; this.color = palette.track }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * d; this.color = palette.muted }
    private var touched: ActivityProfiles.Sample? = null

    private val xMin = samples.minOf { it.x }; private val xMax = samples.maxOf { it.x }.let { if (it - xMin < 1e-6) xMin + 1 else it }
    private val yLo: Double; private val yHi: Double
    init {
        contentDescription = description
        // 2..98 % of the values so one remaining spike cannot squash the curve; nice rounded bounds
        // pace: slower than 30 min/km is shown at the slow edge (a crawl between stops would squash the walking range)
        val ys = samples.filterNot { it.stopped }.map { if (invertY) it.y.coerceAtMost(1800.0) else it.y }.sorted().ifEmpty { listOf(0.0) }
        var lo = ys[(ys.size * 0.02).toInt()]; var hi = ys[(ys.size * 0.98).toInt().coerceAtMost(ys.size - 1)]
        if (hi - lo < 1) { lo -= 5; hi += 5 }
        val step = niceStep((hi - lo) / 4)
        yLo = floor(lo / step) * step; yHi = ceil(hi / step) * step
    }
    private val yStep = niceStep((yHi - yLo) / 4)

    private fun niceStep(raw: Double): Double {
        val e = 10.0.pow(floor(log10(raw.coerceAtLeast(1e-6))))
        return listOf(1.0, 2.0, 2.5, 5.0, 10.0).first { it * e >= raw } * e
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (170 * d).toInt())

    private val left get() = 44 * d
    private val right get() = width - 8 * d
    private val top get() = 10 * d
    private val bottom get() = height - 22 * d
    private fun px(x: Double) = (left + (x - xMin) / (xMax - xMin) * (right - left)).toFloat()
    private fun py(y: Double): Float {
        if (y == ActivityProfiles.STOPPED) return bottom - line.strokeWidth // standstill: zero line just above the axis, visible
        val f = ((y.coerceIn(yLo, yHi) - yLo) / (yHi - yLo))
        return (if (invertY) top + f * (bottom - top) else bottom - f * (bottom - top)).toFloat()
    }

    override fun onDraw(canvas: Canvas) {
        var y = yLo
        text.textAlign = Paint.Align.RIGHT
        while (y <= yHi + 1e-9) {
            val p = py(y); canvas.drawLine(left, p, right, p, grid)
            canvas.drawText(yLabel(y), left - 6 * d, p + 4 * d, text); y += yStep
        }
        text.textAlign = Paint.Align.CENTER
        val xs = niceStep((xMax - xMin) / 4)
        var x = ceil(xMin / xs) * xs
        while (x <= xMax + 1e-9) { canvas.drawText(xLabel(x), px(x), height - 6 * d, text); x += xs }
        // the fill goes to the lower edge: the slow end for pace, the ground for elevation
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
            canvas.drawLine(sx, top, sx, bottom, line.apply { strokeWidth = 1f * d })
            line.strokeWidth = 2f * d
            canvas.drawCircle(sx, sy, 4.5f * d, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = curveColor })
            val label = marker(s); text.color = palette.ink; text.textSize = 12f * d
            val w = text.measureText(label); val lx = (sx).coerceIn(left + w / 2, right - w / 2)
            canvas.drawRect(lx - w / 2 - 4 * d, top, lx + w / 2 + 4 * d, top + 17 * d, Paint().apply { this.color = palette.card })
            canvas.drawText(label, lx, top + 13 * d, text); text.color = palette.muted; text.textSize = 11f * d
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val x = xMin + ((e.x - left) / (right - left)).coerceIn(0f, 1f) * (xMax - xMin)
                touched = samples.minByOrNull { kotlin.math.abs(it.x - x) }; invalidate(); return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { parent?.requestDisallowInterceptTouchEvent(false); return true }
        }
        return super.onTouchEvent(e)
    }
}

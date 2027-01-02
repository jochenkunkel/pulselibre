package de.pulselibre.activities

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import de.pulselibre.AppPalette
import de.pulselibre.positiontracking.PositionPoint

/**
 * #792 offline track: the phone track on a neutral ground, coloured by speed when timestamps and precise fixes carry it,
 * otherwise one colour. Start = green dot, finish = chequered flag. No map tiles, nothing leaves the phone.
 * #1419: with [selection] the chosen window is coloured, excluded segments stay grey/dashed and new start/end markers
 * are drawn; stored points are untouched.
 */
class TrackView(context: Context, points: List<PositionPoint>, selection: TrackSelection? = null) : View(context) {
    private val palette = AppPalette.of(context)
    /** Mutable so the editor updates the overlay without rebuilding the view or touching stored points (#1419). */
    var selection: TrackSelection? = selection
    private val pts = TrackSpeeds.precise(points).ifEmpty { points.sortedBy { it.timeMs } }
    private val segments = TrackSpeeds.smoothed(points)
    private val rawSegments = TrackSpeeds.segments(points)
    val scale: Pair<Double, Double>? = TrackSpeeds.scale(segments)
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 4.5f * density; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val excludedLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3.5f * density; strokeCap = Paint.Cap.ROUND
        color = if (palette.dark) 0xFF77738A.toInt() else 0xFF9A96AA.toInt()
        pathEffect = DashPathEffect(floatArrayOf(5 * density, 5 * density), 0f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val endColor = if (palette.dark) 0xFFBB86FC.toInt() else 0xFF6D28D9.toInt()
    private val startColor = Color.parseColor("#2EBD59")

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (w * 0.75f).toInt().coerceAtMost((360 * density).toInt()))
    }

    fun updateSelection(selection: TrackSelection?) {
        this.selection = selection
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(palette.track)
        if (pts.size < 2) return
        val minLat = pts.minOf { it.latitude }; val maxLat = pts.maxOf { it.latitude }
        val minLon = pts.minOf { it.longitude }; val maxLon = pts.maxOf { it.longitude }
        val k = Math.cos(Math.toRadians((minLat + maxLat) / 2))
        val spanX = ((maxLon - minLon) * k).coerceAtLeast(1e-6); val spanY = (maxLat - minLat).coerceAtLeast(1e-6)
        val pad = 20 * density
        val s = minOf((width - 2 * pad) / spanX, (height - 2 * pad) / spanY)
        val ox = (width - spanX * s) / 2; val oy = (height - spanY * s) / 2
        fun x(p: PositionPoint) = (ox + (p.longitude - minLon) * k * s).toFloat()
        fun y(p: PositionPoint) = (height - oy - (p.latitude - minLat) * s).toFloat()
        fun segmentSelected(seg: TrackSegment): Boolean {
            val sel = selection ?: return true
            val mid = (seg.from.timeMs + seg.to.timeMs) / 2
            return mid in sel.startMs..sel.endMs
        }
        val segs = if (selection == null) segments else rawSegments
        if (segs.isNotEmpty()) {
            segs.forEach { seg ->
                val selected = segmentSelected(seg)
                when {
                    !selected -> canvas.drawLine(x(seg.from), y(seg.from), x(seg.to), y(seg.to), excludedLine)
                    scale != null && selection == null -> {
                        line.color = TrackSpeeds.color(seg.speedMps, scale)
                        canvas.drawLine(x(seg.from), y(seg.from), x(seg.to), y(seg.to), line)
                    }
                    scale != null -> {
                        line.color = TrackSpeeds.color(seg.speedMps, scale)
                        canvas.drawLine(x(seg.from), y(seg.from), x(seg.to), y(seg.to), line)
                    }
                    else -> {
                        line.color = palette.accent
                        canvas.drawLine(x(seg.from), y(seg.from), x(seg.to), y(seg.to), line)
                    }
                }
            }
        } else {
            line.color = if (selection == null) palette.accent else excludedLine.color
            val path = Path().apply { moveTo(x(pts[0]), y(pts[0])); pts.drop(1).forEach { lineTo(x(it), y(it)) } }
            canvas.drawPath(path, if (selection == null) line else excludedLine)
        }
        val sel = selection
        if (sel == null) {
            val first = pts.first(); val last = pts.last()
            fill.color = Color.WHITE; canvas.drawCircle(x(first), y(first), 8 * density, fill)
            fill.color = startColor; canvas.drawCircle(x(first), y(first), 6 * density, fill)
            drawFlag(canvas, x(last), y(last))
        } else {
            val selectedPts = pts.filter { it.timeMs in sel.startMs..sel.endMs }
            if (selectedPts.isNotEmpty()) {
                val first = selectedPts.first(); val last = selectedPts.last()
                fill.color = Color.WHITE; canvas.drawCircle(x(first), y(first), 9 * density, fill)
                fill.color = startColor; canvas.drawCircle(x(first), y(first), 6.5f * density, fill)
                fill.color = Color.WHITE; canvas.drawCircle(x(last), y(last), 9 * density, fill)
                fill.color = endColor; canvas.drawCircle(x(last), y(last), 6.5f * density, fill)
            }
            sel.selectedTimeMs?.let { selected ->
                val nearest = pts.minByOrNull { kotlin.math.abs(it.timeMs - selected) }
                if (nearest != null && kotlin.math.abs(nearest.timeMs - selected) <= 15_000L) {
                    fill.color = Color.WHITE; canvas.drawCircle(x(nearest), y(nearest), 10 * density, fill)
                    fill.color = palette.ink; canvas.drawCircle(x(nearest), y(nearest), 4 * density, fill)
                }
            }
        }
    }

    private fun drawFlag(c: Canvas, fx: Float, fy: Float) {
        val d = density
        fill.color = palette.ink
        c.drawRect(fx - 1 * d, fy - 18 * d, fx + 1 * d, fy, fill)
        val cell = 3 * d
        for (r in 0 until 3) for (col in 0 until 4) {
            fill.color = if ((r + col) % 2 == 0) Color.BLACK else Color.WHITE
            val l = fx + 1 * d + col * cell; val t = fy - 18 * d + r * cell
            c.drawRect(l, t, l + cell, t + cell, fill)
        }
    }
}

/** Legend "Geschwindigkeit (km/h)": the colour ramp with its numeric ends. */
class SpeedLegendView(context: Context, private val scale: Pair<Double, Double>) : View(context) {
    private val palette = AppPalette.of(context)
    private val d = resources.displayMetrics.density
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12 * d; color = palette.muted }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (34 * d).toInt())

    override fun onDraw(canvas: Canvas) {
        val stops = TrackSpeeds.stopColors()
        bar.shader = android.graphics.LinearGradient(0f, 0f, width.toFloat(), 0f, stops, null, android.graphics.Shader.TileMode.CLAMP)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), 8 * d, 4 * d, 4 * d, bar)
        val lo = "%.1f".format(scale.first * 3.6); val hi = "%.1f".format(scale.second * 3.6)
        val mid = "%.1f".format((scale.first + scale.second) / 2 * 3.6)
        canvas.drawText(lo, 0f, 26 * d, text)
        canvas.drawText(mid, width / 2f - text.measureText(mid) / 2, 26 * d, text)
        canvas.drawText(hi, width - text.measureText(hi), 26 * d, text)
    }
}

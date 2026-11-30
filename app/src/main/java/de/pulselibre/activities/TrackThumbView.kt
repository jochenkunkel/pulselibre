package de.pulselibre.activities

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackSummary
import kotlin.math.cos
import kotlin.math.max

/**
 * #812 5.5: a pure route miniature (no map, no network): the precise fixes as one mint line, north up, aspect ratio kept,
 * round joins. A loop stays a loop, an A–B route stays open; gaps (> 60 s or > 200 m without a fix) are not bridged.
 * Long tracks are thinned to about 300 points. [usable] is false for indoor / too few precise fixes – then omit the view.
 */
@SuppressLint("ViewConstructor")
class TrackThumbView(context: Context, points: List<PositionPoint>, private val color: Int) : View(context) {
    private val pts = TrackSpeeds.precise(points).let { p -> if (p.size <= 300) p else p.filterIndexed { i, _ -> i % (p.size / 300 + 1) == 0 } }
    val usable: Boolean = pts.size >= 10 &&
        pts.zipWithNext().sumOf { (a, b) -> PositionTrackSummary.haversine(a, b) } >= 100.0
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.2f * resources.displayMetrics.density; this.color = this@TrackThumbView.color
    }
    private val path = Path()
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
        this.color = Color.argb(110, Color.red(this@TrackThumbView.color), Color.green(this@TrackThumbView.color), Color.blue(this@TrackThumbView.color))
    }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onMeasure(w: Int, h: Int) {
        val d = resources.displayMetrics.density
        setMeasuredDimension((80 * d).toInt(), (40 * d).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        if (!usable) return
        val d = resources.displayMetrics.density
        canvas.drawRoundRect(d, d, width - d, height - d, 7f * d, 7f * d, frame)
        val pad = 7f * d
        val lat0 = pts.map { it.latitude }.average()
        val xs = pts.map { it.longitude * cos(Math.toRadians(lat0)) }; val ys = pts.map { it.latitude }
        val minX = xs.min(); val maxX = xs.max(); val minY = ys.min(); val maxY = ys.max()
        val span = max(maxX - minX, maxY - minY).coerceAtLeast(1e-9)
        val scale = minOf((width - 2 * pad) / (maxX - minX).coerceAtLeast(1e-9), (height - 2 * pad) / (maxY - minY).coerceAtLeast(1e-9))
            .takeIf { it.isFinite() } ?: ((width - 2 * pad) / span)
        val offX = (width - (maxX - minX) * scale) / 2; val offY = (height - (maxY - minY) * scale) / 2
        path.reset()
        pts.forEachIndexed { i, p ->
            val x = (offX + (xs[i] - minX) * scale).toFloat(); val y = (height - offY - (ys[i] - minY) * scale).toFloat() // north up
            val gap = i > 0 && (p.timeMs - pts[i - 1].timeMs > 60_000 || PositionTrackSummary.haversine(pts[i - 1], p) > 200)
            if (i == 0 || gap) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, line)
    }
}

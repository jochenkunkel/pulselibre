package de.pulselibre

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path

/**
 * Owner 11.12.2026: the thin marker line on the stress and energy scales was hard to see. A downward triangle above
 * the bar points at the value; a dark outline keeps it visible on every bar colour.
 */
internal object ScaleMarker {
    /** Vertical room above the bar for the triangle, in dp. */
    const val HEIGHT_DP = 10f
    const val WIDTH_DP = 12f

    /** Triangle corners (x, y pairs): base on top, tip at [tipY]; pure so it can be tested. */
    fun triangle(x: Float, tipY: Float, density: Float): FloatArray {
        val halfW = WIDTH_DP * density / 2f
        val top = tipY - HEIGHT_DP * density
        return floatArrayOf(x - halfW, top, x + halfW, top, x, tipY)
    }

    fun draw(canvas: Canvas, x: Float, tipY: Float, density: Float, fill: Paint, outline: Paint) {
        val p = triangle(x, tipY, density)
        val path = Path().apply { moveTo(p[0], p[1]); lineTo(p[2], p[3]); lineTo(p[4], p[5]); close() }
        fill.style = Paint.Style.FILL
        outline.style = Paint.Style.STROKE
        outline.strokeJoin = Paint.Join.ROUND
        outline.strokeWidth = 1.5f * density
        canvas.drawPath(path, fill)
        canvas.drawPath(path, outline)
    }
}

package de.pulselibre

import android.graphics.Canvas
import android.graphics.Paint

/**
 * One look for "no data here" in every chart (owner 29.11.2026): a light grey box with 45° hatching, clipped to the gap,
 * and the label "keine Daten" when it fits. Used for band not worn, charging or recording off – the chart never draws a
 * line across such a time, and the gap is readable without colour.
 */
internal object ChartGaps {
    /** Index runs of missing values inside [0, lastIndex]; a run is half-open [from, to) in value indices. */
    fun missingRuns(values: List<Double?>, lastIndex: Int = values.lastIndex): List<IntRange> {
        val out = ArrayList<IntRange>()
        var start = -1
        for (i in 0..lastIndex.coerceAtMost(values.lastIndex)) {
            if (values[i] == null) { if (start < 0) start = i }
            else if (start >= 0) { out += start until i; start = -1 }
        }
        if (start >= 0) out += start..lastIndex.coerceAtMost(values.lastIndex)
        return out
    }

    class Style(val color: Int, density: Float) {
        val fill = Paint().apply { this.color = color; alpha = 34; style = Paint.Style.FILL }
        val hatch = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; alpha = 110; style = Paint.Style.STROKE; strokeWidth = 0.8f * density }
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; textAlign = Paint.Align.CENTER; textSize = 10f * density }
        val step = 8f * density
    }

    /** Draws one hatched gap box from [left] to [right]; [text] only when it fits. */
    fun draw(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, style: Style, text: String? = null) {
        if (right <= left) return
        canvas.save(); canvas.clipRect(left, top, right, bottom)
        canvas.drawRect(left, top, right, bottom, style.fill)
        val h = bottom - top
        var sx = left - h
        while (sx < right) { canvas.drawLine(sx, bottom, sx + h, top, style.hatch); sx += style.step }
        canvas.restore()
        if (text != null && right - left > style.label.measureText(text) + 8f) {
            canvas.drawText(text, (left + right) / 2f, (top + bottom) / 2f + style.label.textSize / 3f, style.label)
        }
    }
}

package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * Stage intervals as filled steps on a true time axis (#762): one row per stage (awake top, deep bottom), each interval
 * filled in its stage colour until the next report. Gaps stay empty; nothing is drawn after the last report.
 */
internal class SleepStageStripView(context: Context, private val night: SleepStages.Night, private val track: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    val segments = SleepStages.segments(night.events)

    override fun onDraw(canvas: Canvas) {
        val first = night.firstMs ?: return
        val last = night.lastMs ?: return
        val span = (last - first).coerceAtLeast(60_000L).toFloat()
        val pad = 6 * density
        val rows = SleepStages.LEGEND_ORDER.size
        val rowH = (height - 2 * pad) / rows
        paint.color = track; paint.strokeWidth = density; paint.style = Paint.Style.STROKE
        for (row in 0..rows) canvas.drawLine(pad, pad + rowH * row, width - pad, pad + rowH * row, paint)
        paint.style = Paint.Style.FILL
        fun x(t: Long) = pad + (width - 2 * pad) * ((t - first) / span)
        for (s in segments) {
            val row = SleepStages.LEGEND_ORDER.indexOf(s.code)
            paint.color = SleepStages.COLORS[s.code] ?: track
            // the bar reaches from its row down to the bottom, so the step height itself shows the stage
            canvas.drawRect(x(s.startMs), pad + rowH * row + density, maxOf(x(s.endMs), x(s.startMs) + density), height - pad, paint)
        }
    }
}

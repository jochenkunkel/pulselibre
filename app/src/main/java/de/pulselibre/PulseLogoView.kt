package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * Small app mark: violet rounded square with a white pulse line (decorative).
 * In the light theme the header banner is almost the same violet as the mark, so [outline] adds a thin light edge there
 * (found at the S25 acceptance, light mode); the dark theme keeps the plain mark.
 */
internal class PulseLogoView(context: Context, private val outline: Boolean = !AppPalette.of(context).dark) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DesignTokens.BRAND_PURPLE }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt(); style = Paint.Style.STROKE }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private val path = Path()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    /**
     * #801: while a band activity verifiably runs, the pulse line glows green and a heartbeat travels along it; the mark
     * is then a shortcut to the running activity. Without activity it is the static original. Reduced motion (animator
     * scale 0) keeps the green line without movement; the availability of the shortcut never depends on the animation.
     */
    var activityRunning = false
        set(value) {
            if (field == value) return
            field = value
            if (value) startBeat() else stopBeat()
            invalidate()
        }
    private var phase = 0f
    private var animator: android.animation.ValueAnimator? = null
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val measure = android.graphics.PathMeasure()
    private val segment = Path()

    private fun startBeat() {
        if (android.animation.ValueAnimator.areAnimatorsEnabled().not()) return
        animator?.cancel()
        animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400L; repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            if (isAttachedToWindow) start()
        }
    }

    private fun stopBeat() { animator?.cancel(); animator = null; phase = 0f }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (activityRunning) startBeat() }
    override fun onDetachedFromWindow() { stopBeat(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, w * 0.26f, w * 0.26f, fill)
        if (outline) {
            val stroke = resources.displayMetrics.density * 1.5f
            edge.strokeWidth = stroke
            rect.inset(stroke / 2f, stroke / 2f)
            canvas.drawRoundRect(rect, w * 0.26f - stroke / 2f, w * 0.26f - stroke / 2f, edge)
        }
        line.strokeWidth = w * 0.075f
        path.reset()
        path.moveTo(w * 0.16f, h * 0.54f); path.lineTo(w * 0.34f, h * 0.54f); path.lineTo(w * 0.42f, h * 0.30f)
        path.lineTo(w * 0.54f, h * 0.76f); path.lineTo(w * 0.62f, h * 0.54f); path.lineTo(w * 0.84f, h * 0.54f)
        if (!activityRunning) { canvas.drawPath(path, line); return }
        line.color = ACTIVE_GREEN; canvas.drawPath(path, line); line.color = 0xFFFFFFFF.toInt()
        if (animator == null) return
        // a bright pulse runs along the line once per beat
        measure.setPath(path, false)
        val len = measure.length; val head = phase * len * 1.3f
        segment.reset()
        if (measure.getSegment((head - len * 0.28f).coerceAtLeast(0f), head.coerceAtMost(len), segment, true)) {
            glow.strokeWidth = w * 0.11f; glow.color = 0xFFB9F6CA.toInt()
            canvas.drawPath(segment, glow)
        }
    }

    companion object { const val ACTIVE_GREEN = 0xFF2EE07A.toInt() }
}

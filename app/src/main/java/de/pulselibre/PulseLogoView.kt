package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * The original app icon (design/pulselibre-icon.svg: shoulder fixation and a small heart with a pulse line), drawn
 * from its vector paths. #801 (owner 29.11.2026, reference design/status-icons/heartbeat-active-reference.svg and
 * design/pulselibre-heartbeat-active-reference.gif): while a band activity verifiably runs, only the pulse line inside
 * the heart turns green and a light runs along it; shoulder, arm, heart outline, background and size never change.
 * In the light theme the header banner is almost the same violet as the mark, so [outline] adds a thin light edge.
 */
internal class PulseLogoView(context: Context, private val outline: Boolean = !AppPalette.of(context).dark) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DesignTokens.BRAND_PURPLE }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt(); style = Paint.Style.STROKE }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()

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

    private fun startBeat() {
        if (android.animation.ValueAnimator.areAnimatorsEnabled().not()) return
        animator?.cancel()
        animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600L; repeatCount = android.animation.ValueAnimator.INFINITE // as in the reference SVG
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            if (isAttachedToWindow) start()
        }
    }

    private fun stopBeat() { animator?.cancel(); animator = null; phase = 0f }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (activityRunning) startBeat() }
    override fun onDetachedFromWindow() { stopBeat(); super.onDetachedFromWindow() }

    private class Stroke(val path: Path, val width: Float, val alpha: Int)
    private val icon: List<Stroke> = listOf(
        Stroke(parse("M 105 100 Q 180 38 255 90 Q 340 42 415 115"), 13f, 140),
        Stroke(parse("M 160 185 Q 176 132 229 145 Q 276 151 272 198 Q 264 245 230 255 L 216 404"), 24f, 102),
        Stroke(parse("M 157 170 L 146 380"), 20f, 255),
        Stroke(parse("M 158 183 L 228 165 M 155 211 L 246 186 M 153 239 L 246 209 M 151 277 L 203 284 M 148 317 L 198 327 M 146 356 L 194 369"), 10f, 255),
        Stroke(parse("M 265 306 C 241 273 266 240 298 249 C 319 253 329 268 337 278 C 352 256 371 251 391 264 C 423 286 410 322 385 349 L 337 394 L 285 349"), 13f, 255)
    )
    private val ecg = parse("M 275 319 H 302 L 316 296 L 331 343 L 346 309 L 357 320 H 390")
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, w * 108f / 512f, h * 108f / 512f, fill)
        if (outline) {
            val stroke = resources.displayMetrics.density * 1.5f
            edge.strokeWidth = stroke
            rect.inset(stroke / 2f, stroke / 2f)
            canvas.drawRoundRect(rect, w * 108f / 512f - stroke / 2f, h * 108f / 512f - stroke / 2f, edge)
        }
        canvas.save(); canvas.scale(w / 512f, h / 512f)
        line.color = 0xFFFFFFFF.toInt()
        for (s in icon) { line.strokeWidth = s.width; line.alpha = s.alpha; canvas.drawPath(s.path, line) }
        line.alpha = 255; line.strokeWidth = 9f
        if (!activityRunning) { canvas.drawPath(ecg, line); canvas.restore(); return }
        // active: green base line at 50 %, and (unless motion is reduced) a light dash travelling along it
        line.color = BASE_GREEN; line.alpha = 128; canvas.drawPath(ecg, line); line.alpha = 255; line.color = 0xFFFFFFFF.toInt()
        dash.strokeWidth = 9f; dash.color = LIGHT_GREEN
        dash.pathEffect = android.graphics.DashPathEffect(floatArrayOf(34f, 180f), 40f - phase * 214f)
        if (animator == null) dash.pathEffect = null // reduced motion: the whole line glows, nothing moves
        canvas.drawPath(ecg, dash)
        canvas.restore()
    }

    companion object {
        const val ACTIVE_GREEN = 0xFF2EE07A.toInt()
        private const val BASE_GREEN = 0xFF6FFFB0.toInt()
        private const val LIGHT_GREEN = 0xFFA8FFD0.toInt()
        private fun parse(d: String): Path = androidx.core.graphics.PathParser.createPathFromPathData(d)
    }
}

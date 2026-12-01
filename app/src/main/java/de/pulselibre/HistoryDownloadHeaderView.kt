package de.pulselibre

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import android.widget.TextView

/** #854: a quiet, indeterminate status for the existing logical historical download. */
internal class HistoryDownloadHeaderView(context: Context) : LinearLayout(context) {
    private val ring = Ring(context)
    private val text = TextView(context).apply {
        text = context.getString(R.string.main_history_header_running)
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(ACCENT)
        includeFontPadding = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    var running = false
        private set

    init {
        tag = "header_history_download"
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val d = resources.displayMetrics.density
        addView(ring, LayoutParams((16 * d + 0.5f).toInt(), (16 * d + 0.5f).toInt()).apply { marginEnd = (6 * d + 0.5f).toInt() })
        addView(text, LayoutParams(0, -2, 1f))
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        visibility = INVISIBLE // reserve exactly the same geometry when idle
    }

    fun show(progress: HistorySyncProgress) {
        if (running == progress.isRunning) return
        running = progress.isRunning
        visibility = if (running) VISIBLE else INVISIBLE
        contentDescription = if (running) text.text else null
        updateAnimation()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); updateAnimation() }
    override fun onDetachedFromWindow() { ring.animate(false); super.onDetachedFromWindow() }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateAnimation()
    }

    private fun updateAnimation() = ring.animate(running && isAttachedToWindow && windowVisibility == VISIBLE)

    private class Ring(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
            strokeWidth = 2 * resources.displayMetrics.density
        }
        private var angle = -90f
        private var animator: ValueAnimator? = null
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        fun animate(active: Boolean) {
            if (!active || !ValueAnimator.areAnimatorsEnabled()) {
                animator?.cancel(); animator = null; angle = -90f; invalidate(); return
            }
            if (animator != null) return
            animator = ValueAnimator.ofFloat(-90f, 270f).apply {
                duration = 1600L; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
                addUpdateListener { angle = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        override fun onDraw(canvas: Canvas) {
            val inset = paint.strokeWidth / 2f + 0.5f
            paint.color = 0x66246477
            canvas.drawOval(inset, inset, width - inset, height - inset, paint)
            paint.color = ACCENT
            canvas.drawArc(inset, inset, width - inset, height - inset, angle, 108f, false, paint)
        }
    }

    companion object { const val ACCENT = 0xFF43E7F5.toInt() }
}

package de.pulselibre.activities

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import de.pulselibre.AppPalette
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Shared, synchronized timeline for the activity editor (#1419 AP2/AP3). All visible metric rows use one absolute
 * time axis; gaps between stored samples are never connected. The two handles can be dragged in both directions;
 * pinch zoom, horizontal pan and a single-tap time readout are supported. Precise/accessible controls live beside it.
 */
@SuppressLint("ViewConstructor")
class ActivityEditorTimelineView(context: Context) : View(context) {
    private val palette = AppPalette.of(context)
    private val density = resources.displayMetrics.density
    private val fontScale = resources.configuration.fontScale
    private val scaled = density * fontScale
    private val zone: ZoneId = ZoneId.systemDefault()
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * scaled; color = palette.muted
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * scaled; color = palette.ink
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.track; strokeWidth = 1f * density
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.8f * density; strokeJoin = Paint.Join.ROUND
    }
    private val dimPaint = Paint().apply { color = 0x99000000.toInt() }
    private val selectedFill = Paint().apply { color = 0x2234C759 }
    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.4f * density
        pathEffect = DashPathEffect(floatArrayOf(5 * density, 4 * density), 0f)
    }
    private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = startColor }
    private val endPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = endColor }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.2f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(zone)
    private val dateTimeFormat = DateTimeFormatter.ofPattern("dd.MM. HH:mm:ss").withZone(zone)
    private val mediumFormat = DateTimeFormatter.ofPattern("dd.MM. HH:mm").withZone(zone)

    private var dataset: ActivityEditDataset? = null
    private var selectionStartMs = 0L
    private var selectionEndMs = 0L
    private var originalStartMs = 0L
    private var originalEndMs = 0L
    private var availableStartMs = 0L
    private var availableEndMs = 0L
    private var viewStartMs = 0L
    private var viewEndMs = 0L
    private var selectedTimeMs: Long? = null
    private var visibleMetrics: Set<String> = setOf("heart_rate", "speed", "altitude")
    var onRangeChanged: ((Long, Long) -> Unit)? = null
    var onTimeSelected: ((Long?) -> Unit)? = null

    private val startColor get() = if (palette.dark) 0xFF52DD7A.toInt() else 0xFF15803D.toInt()
    private val endColor get() = if (palette.dark) 0xFFBB86FC.toInt() else 0xFF6D28D9.toInt()
    // Keep line/title colors readable on both light cards and the dark #171E30 card.
    private val metricColors: IntArray
        get() = if (palette.dark) intArrayOf(
            0xFFFF8A94.toInt(), 0xFF7FB2FF.toInt(), 0xFF66E39A.toInt(), 0xFFFFC078.toInt(),
            0xFFD0B3FF.toInt(), 0xFF74E0F2.toInt(), 0xFFFF93CF.toInt(), 0xFFBDD978.toInt(), 0xFFBFC6D8.toInt(),
        ) else intArrayOf(
            0xFFE45A68.toInt(), 0xFF2F6BFF.toInt(), 0xFF1E9E48.toInt(), 0xFFB45309.toInt(),
            0xFF7C3AED.toInt(), 0xFF0E7490.toInt(), 0xFFBE185D.toInt(), 0xFF4D7C0F.toInt(), 0xFF6B7280.toInt(),
        )

    private val left: Float get() = 68f * density
    private val right: Float get() = width - 10f * density
    private val top: Float get() = maxOf(30f * density, 12f * scaled + 8f * density)
    private val bottomMargin: Float get() = maxOf(26f * density, 12f * scaled + 10f * density)
    private val bottom: Float get() = height - bottomMargin
    private val rowUnit: Float get() = 58f * density * maxOf(1f, fontScale)

    init {
        isFocusable = true
        isClickable = true
        contentDescription = "Aktivitätszeitachse"
    }

    fun setData(
        dataset: ActivityEditDataset,
        startMs: Long,
        endMs: Long,
        availableStart: Long,
        availableEnd: Long,
        metrics: Set<String>,
    ) {
        this.dataset = dataset
        originalStartMs = dataset.originalStartMs
        originalEndMs = dataset.originalEndMs
        availableStartMs = minOf(availableStart, originalStartMs)
        availableEndMs = maxOf(availableEnd, originalEndMs)
        selectionStartMs = startMs.coerceIn(availableStartMs, availableEndMs - 1_000L)
        selectionEndMs = endMs.coerceIn(selectionStartMs + 1_000L, availableEndMs)
        selectedTimeMs = null
        fitViewToOriginal()
        setVisibleMetrics(metrics)
    }

    fun setVisibleMetrics(metrics: Set<String>) {
        visibleMetrics = metrics.ifEmpty { visibleMetrics }
        updateContentDescription()
        requestLayout()
        invalidate()
    }

    fun setSelection(startMs: Long, endMs: Long) {
        selectionStartMs = startMs
        selectionEndMs = endMs
        updateContentDescription()
        invalidate()
    }

    fun setSelectedTime(timeMs: Long?) {
        selectedTimeMs = timeMs
        invalidate()
    }

    fun zoomBy(factor: Double, focusMs: Long? = null) {
        val focus = focusMs ?: ((selectionStartMs + selectionEndMs) / 2)
        val span = (viewEndMs - viewStartMs).toDouble()
        val newSpan = (span / factor).coerceIn(MIN_SPAN_MS.toDouble(), (availableEndMs - availableStartMs).toDouble())
        val frac = if (span > 0) ((focus - viewStartMs) / span).coerceIn(0.0, 1.0) else 0.5
        var start = focus - (newSpan * frac).roundToLong()
        var end = start + newSpan.roundToLong()
        if (start < availableStartMs) { start = availableStartMs; end = start + newSpan.roundToLong() }
        if (end > availableEndMs) { end = availableEndMs; start = end - newSpan.roundToLong() }
        viewStartMs = start
        viewEndMs = maxOf(end, start + 2_000L)
        invalidate()
    }

    fun panBy(deltaMs: Long) {
        val span = viewEndMs - viewStartMs
        val maxStart = availableEndMs - span
        val start = (viewStartMs + deltaMs).coerceIn(availableStartMs, maxOf(availableStartMs, maxStart))
        viewStartMs = start
        viewEndMs = start + span
        invalidate()
    }

    fun visibleSpanMs(): Long = (viewEndMs - viewStartMs).coerceAtLeast(1_000L)

    fun fitViewToOriginal() {
        val original = (originalEndMs - originalStartMs).coerceAtLeast(1_000L)
        val margin = (original * 0.15).roundToLong().coerceAtLeast(60_000L)
        viewStartMs = (originalStartMs - margin).coerceAtLeast(availableStartMs)
        viewEndMs = (originalEndMs + margin).coerceAtMost(availableEndMs)
        if (viewEndMs <= viewStartMs) { viewStartMs = availableStartMs; viewEndMs = availableEndMs }
    }

    fun expandViewToAvailable() {
        viewStartMs = availableStartMs
        viewEndMs = availableEndMs
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val rows = if (dataset == null) 0 else visibleMetrics.size.coerceAtLeast(1)
        // Keep the original density geometry at fontScale 1; large-font users need taller rows so chart titles and
        // min/max labels do not collide when the scaled text is drawn.
        val overhead = maxOf(30f * density, 12f * scaled + 8f * density) + bottomMargin + 36f * density
        val h = (overhead + rows * rowUnit).coerceAtLeast(140f * density).toInt()
        setMeasuredDimension(w, h)
    }

    private fun timeToX(t: Long): Float =
        (left + (t - viewStartMs).toDouble() / (viewEndMs - viewStartMs).coerceAtLeast(1L) * (right - left)).toFloat()

    private fun xToTime(x: Float): Long =
        viewStartMs + ((x - left) / (right - left).coerceAtLeast(1f) * (viewEndMs - viewStartMs)).roundToLong()

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(palette.card)
        val plotW = right - left
        if (plotW <= 0 || bottom <= top) return
        drawRuler(canvas)
        val metrics = ActivityEditEngine.chartMetrics(dataset ?: return, viewStartMs, viewEndMs, visibleMetrics)
        val rowHeight = if (metrics.isEmpty()) bottom - top else (bottom - top) / metrics.size
        if (metrics.isEmpty()) {
            canvas.drawText(context.getString(de.pulselibre.R.string.act_edit_no_metrics), left, top + rowHeight / 2, labelPaint)
        } else {
            metrics.forEachIndexed { index, metric ->
                drawMetricRow(canvas, metric, index, rowHeight, plotW)
            }
        }
        // Selected range highlight and excluded dimming.
        val sx = timeToX(selectionStartMs).coerceIn(left, right)
        val ex = timeToX(selectionEndMs).coerceIn(left, right)
        if (sx > left) canvas.drawRect(left, top, sx, bottom, dimPaint)
        if (ex < right) canvas.drawRect(ex, top, right, bottom, dimPaint)
        canvas.drawRect(sx, top, ex, bottom, selectedFill)
        // Original boundaries remain visible as dashed comparison lines.
        for ((time, color) in listOf(originalStartMs to startColor, originalEndMs to endColor)) {
            val x = timeToX(time)
            if (x in left..right) {
                dashedPaint.color = color
                canvas.drawLine(x, top, x, bottom, dashedPaint)
            }
        }
        selectedTimeMs?.let { selected ->
            val x = timeToX(selected)
            if (x in left..right) {
                dashedPaint.color = palette.muted
                canvas.drawLine(x, top, x, bottom, dashedPaint)
            }
        }
        // Current handles (green start / violet end) with 24dp minimum horizontal touch radius.
        drawHandle(canvas, sx, true)
        drawHandle(canvas, ex, false)
        drawTimeLegend(canvas, sx, ex)
    }

    private fun drawRuler(canvas: Canvas) {
        gridPaint.color = palette.track
        canvas.drawLine(left, top, right, top, gridPaint)
        val span = viewEndMs - viewStartMs
        if (span <= 0) return
        val plotWidth = right - left
        val steps = when {
            fontScale > 1.5f && plotWidth < 260f * density -> 1
            fontScale > 1.12f || plotWidth < 220f * density -> 2
            else -> 4
        }
        val longSpan = span > 12 * 3600_000L
        for (i in 0..steps) {
            val t = viewStartMs + span * i / steps
            val x = timeToX(t)
            canvas.drawLine(x, top - 4 * density, x, top, gridPaint)
            val label = if (longSpan) mediumFormat.format(Instant.ofEpochMilli(t)) else timeFormat.format(Instant.ofEpochMilli(t))
            axisPaint.textAlign = when (i) { 0 -> Paint.Align.LEFT; steps -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
            canvas.drawText(label, x.coerceIn(left, right), top - 7 * density, axisPaint)
        }
        axisPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawMetricRow(canvas: Canvas, metric: ActivityChartMetric, index: Int, rowHeight: Float, plotW: Float) {
        val rowTop = top + index * rowHeight + 6 * scaled
        val rowBottom = top + (index + 1) * rowHeight - 4 * scaled
        val plotInset = if (fontScale > 1.12f) 26f * scaled else 14f * density
        val all = metric.runs.flatMap { it.samples }
        val min = all.minOfOrNull { it.value } ?: return
        val max = all.maxOfOrNull { it.value } ?: return
        val range = (max - min).takeIf { it > 1e-9 } ?: 1.0
        canvas.drawLine(left, rowTop, right, rowTop, gridPaint)
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.color = metricColors[index % metricColors.size]
        canvas.drawText(metricLabel(metric.key), left + 4 * density, rowTop + 11 * scaled, labelPaint)
        labelPaint.color = palette.muted
        axisPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(formatMetric(min, metric.unit), left - 4 * density, rowTop + 11 * scaled, axisPaint)
        canvas.drawText(formatMetric(max, metric.unit), left - 4 * density, rowTop + 23 * scaled, axisPaint)
        axisPaint.textAlign = Paint.Align.LEFT
        fun y(value: Double): Float = (rowBottom - ((value - min) / range).toFloat() * (rowBottom - rowTop - plotInset - 2f * density))
            .coerceIn(rowTop + plotInset, rowBottom)
        linePaint.color = metricColors[index % metricColors.size]
        for (run in metric.runs) {
            val samples = run.samples
            if (samples.size == 1) {
                val p = samples.single()
                canvas.drawCircle(timeToX(p.timeMs), y(p.value), 2.2f * density, fillPaint.apply { color = linePaint.color })
                continue
            }
            val step = (samples.size / (plotW / (2 * density)).coerceAtLeast(20f)).toInt().coerceAtLeast(1)
            val path = Path()
            var first = true
            for ((i, p) in samples.withIndex()) {
                if (i % step != 0 && i != samples.lastIndex) continue
                val x = timeToX(p.timeMs)
                if (x < left - 1 || x > right + 1) continue
                if (first) { path.moveTo(x, y(p.value)); first = false } else path.lineTo(x, y(p.value))
            }
            if (!first) canvas.drawPath(path, linePaint)
        }
    }

    private fun drawHandle(canvas: Canvas, x: Float, isStart: Boolean) {
        val paint = if (isStart) startPaint else endPaint
        val y = top
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.6f * density
        canvas.drawLine(x, top, x, bottom, paint)
        paint.style = Paint.Style.FILL
        handleFill.color = palette.card
        canvas.drawCircle(x, y, 10 * density, handleFill)
        handleStroke.color = paint.color
        canvas.drawCircle(x, y, 10 * density, handleStroke)
        fillPaint.color = paint.color
        canvas.drawCircle(x, y, 6 * density, fillPaint)
    }

    private fun drawTimeLegend(canvas: Canvas, sx: Float, ex: Float) {
        labelPaint.color = startColor
        labelPaint.textAlign = Paint.Align.LEFT
        val legendBaseline = bottom + if (fontScale > 1.12f) 12f * scaled else 16f * density
        val startTime = timeFormat.format(Instant.ofEpochMilli(selectionStartMs))
        val endTime = timeFormat.format(Instant.ofEpochMilli(selectionEndMs))
        val fullStart = context.getString(de.pulselibre.R.string.act_edit_start) + " " + startTime
        val fullEnd = context.getString(de.pulselibre.R.string.act_edit_end) + " " + endTime
        // On narrow displays with large fonts the two full labels collide; keep the colour-coded times readable.
        val shortLabels = labelPaint.measureText(fullStart) + labelPaint.measureText(fullEnd) + 8f * density > right - left
        canvas.drawText(if (shortLabels) startTime else fullStart, left, legendBaseline, labelPaint)
        labelPaint.color = endColor
        labelPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(if (shortLabels) endTime else fullEnd, right, legendBaseline, labelPaint)
        labelPaint.textAlign = Paint.Align.LEFT
    }

    private fun metricLabel(key: String): String = context.getString(when (key) {
        "heart_rate" -> de.pulselibre.R.string.act_edit_metric_heart_rate
        "speed" -> de.pulselibre.R.string.act_edit_metric_speed
        "altitude" -> de.pulselibre.R.string.act_edit_metric_altitude
        "cadence" -> de.pulselibre.R.string.act_edit_metric_cadence
        "distance" -> de.pulselibre.R.string.act_edit_metric_distance
        "respiration" -> de.pulselibre.R.string.act_edit_metric_respiration
        "spo2" -> de.pulselibre.R.string.act_edit_metric_spo2
        "steps" -> de.pulselibre.R.string.act_edit_metric_steps
        "power" -> de.pulselibre.R.string.act_edit_metric_power
        "rr_ms" -> de.pulselibre.R.string.act_edit_metric_rr
        else -> de.pulselibre.R.string.act_edit_metric_other
    })

    private fun formatMetric(value: Double, unit: String): String =
        if (abs(value) >= 100 || value == value.toLong().toDouble()) "%.0f".format(java.util.Locale.getDefault(), value)
        else "%.1f".format(java.util.Locale.getDefault(), value)

    private fun updateContentDescription() {
        if (dataset == null) return
        contentDescription = context.getString(
            de.pulselibre.R.string.act_edit_timeline_cd,
            dateTimeFormat.format(Instant.ofEpochMilli(selectionStartMs)),
            dateTimeFormat.format(Instant.ofEpochMilli(selectionEndMs)),
        )
    }

    private enum class Mode { NONE, HANDLE_START, HANDLE_END, PAN, PINCH }
    private var mode = Mode.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var moved = false
    private var pinchStartSpan = 0L
    private var pinchStartViewStart = 0L
    private var pinchFocusMs = 0L
    private var pinchStartDistance = 1f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (dataset == null) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; lastX = event.x; moved = false
                val startX = timeToX(selectionStartMs)
                val endX = timeToX(selectionEndMs)
                val ds = abs(event.x - startX)
                val de = abs(event.x - endX)
                mode = when {
                    ds <= 24 * density && ds <= de -> Mode.HANDLE_START
                    de <= 24 * density -> Mode.HANDLE_END
                    else -> Mode.PAN
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    mode = Mode.PINCH
                    pinchStartDistance = distance(event, 0, 1).coerceAtLeast(1f)
                    pinchStartSpan = (viewEndMs - viewStartMs).coerceAtLeast(1_000L)
                    pinchStartViewStart = viewStartMs
                    val mid = (event.getX(0) + event.getX(1)) / 2f
                    pinchFocusMs = xToTime(mid)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == Mode.PINCH && event.pointerCount >= 2) {
                    val dist = distance(event, 0, 1).coerceAtLeast(1f)
                    val currentSpan = viewEndMs - viewStartMs
                    val availableSpan = (availableEndMs - availableStartMs).coerceAtLeast(1_000L)
                    val newSpan = (pinchStartSpan * pinchStartDistance / dist).roundToLong()
                        .coerceIn(MIN_SPAN_MS, availableSpan)
                    val frac = if (pinchStartSpan > 0) (pinchFocusMs - pinchStartViewStart).toDouble() / pinchStartSpan else 0.5
                    var start = pinchFocusMs - (newSpan * frac).roundToLong()
                    if (start < availableStartMs) start = availableStartMs
                    if (start + newSpan > availableEndMs) start = availableEndMs - newSpan
                    viewStartMs = start
                    viewEndMs = start + newSpan
                    if (currentSpan < 0) return true
                    invalidate()
                    moved = true
                    return true
                }
                if (abs(event.x - downX) > 4 * density || abs(event.y - downY) > 4 * density) moved = true
                when (mode) {
                    Mode.HANDLE_START, Mode.HANDLE_END -> {
                        val t = xToTime(event.x)
                        val snapped = ((t + 500L) / 1000L) * 1000L
                        if (mode == Mode.HANDLE_START) {
                            val newStart = snapped.coerceIn(availableStartMs, selectionEndMs - 1_000L)
                            if (newStart != selectionStartMs) {
                                selectionStartMs = newStart
                                onRangeChanged?.invoke(selectionStartMs, selectionEndMs)
                            }
                        } else {
                            val newEnd = snapped.coerceIn(selectionStartMs + 1_000L, availableEndMs)
                            if (newEnd != selectionEndMs) {
                                selectionEndMs = newEnd
                                onRangeChanged?.invoke(selectionStartMs, selectionEndMs)
                            }
                        }
                        updateContentDescription()
                        invalidate()
                    }
                    Mode.PAN -> {
                        val dx = event.x - lastX
                        val delta = (-(dx / (right - left).coerceAtLeast(1f) * (viewEndMs - viewStartMs)).roundToLong())
                        panBy(delta)
                    }
                    else -> {}
                }
                lastX = event.x
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved && mode == Mode.PAN) {
                    val t = xToTime(event.x).coerceIn(availableStartMs, availableEndMs)
                    selectedTimeMs = t
                    onTimeSelected?.invoke(t)
                    performClick()
                    invalidate()
                }
                mode = Mode.NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                mode = Mode.NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun distance(event: MotionEvent, a: Int, b: Int): Float {
        val dx = event.getX(a) - event.getX(b)
        val dy = event.getY(a) - event.getY(b)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private companion object {
        const val MIN_SPAN_MS = 30_000L
    }
}

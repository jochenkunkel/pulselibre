package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/**
 * Compact header actions: band status, actual band battery and settings. The wearable outline stays visible in every
 * state; a distinct screen glyph and status dot describe the state. No decorative badge or background.
 */
internal class WearableStatusButton(context: Context) : View(context) {
    var state: WearState = WearState.UNKNOWN
        private set
    var activityRunning = false
        set(value) { if (field != value) { field = value; invalidate() } }
    var batteryPercent: Int? = null
        private set
    /** The shown value is only the last known one (offline or older than 12 h): drawn grey. */
    var batteryStale: Boolean = false
    /** #801 E: small bolt inside the battery while the band reports charging. */
    var batteryCharging: Boolean = false
        private set
    /**
     * Narrow phones place the offline label under the wearable instead of beside it. All three targets remain 48 dp.
     */
    var compact: Boolean = false
        set(value) { field = value; requestLayout(); invalidate() }

    private val density = resources.displayMetrics.density
    // The expanded backdrop is dark in both themes; the pinned row changes contrast when it reaches the light page.
    private val dark = AppPalette.of(context).dark
    var onPage = false
        set(value) { if (field != value) { field = value; invalidate() } }
    private val ink get() = if (onPage && !dark) INK else 0xFFF4EFFA.toInt()
    private val muted get() = if (onPage && !dark) MUTED else 0xFFC4BCD5.toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** Sized in design units: the canvas is scaled to the view height (48 units). */
    private val innerText = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textSize = 11f; textAlign = Paint.Align.CENTER }
    private val rect = RectF()
    private val boltPath = androidx.core.graphics.PathParser.createPathFromPathData("M 39 5 L 32 15 H 37 L 35 23 L 44 12 H 38 L 39 5 Z")

    init {
        // Drawing only: the three touch areas of [WearableStatusControl] carry clicks and TalkBack labels.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        minimumHeight = (48 * density).toInt()
    }

    fun show(state: WearState, battery: WearableStatus.BatteryShown?) {
        val percent = battery?.percent
        val stale = battery != null && !battery.current
        val charging = battery?.charging == true
        val changed = state != this.state || percent != batteryPercent || stale != batteryStale || charging != batteryCharging
        batteryCharging = charging
        this.state = state
        batteryPercent = percent
        batteryStale = stale
        if (changed) invalidate() // polled every second: draw only on a real change
    }

    /** Touch-area widths in design units (status | battery | settings) for the current variant. */
    internal fun zoneUnits(): Triple<Float, Float, Float> =
        if (compact) Triple(48f, 48f, 48f) else Triple(72f, 48f, 48f)

    // Horizontal layout in design units, with the visuals centered over their touch zones.
    private val statusDx get() = if (compact) -16f else -24f
    private val batteryDx get() = zoneUnits().first - 52f
    private val gearX get() = zoneUnits().first + 72f
    private val designWidth get() = zoneUnits().let { it.first + it.second + it.third }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((designWidth * density).toInt(), (48 * density).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val s = height / 48f
        canvas.save()
        canvas.scale(s, s)
        // Three independent header actions: no shared capsule, border or divider.
        // The transparent 48 dp touch zones remain unchanged in WearableStatusControl.
        paint.style = Paint.Style.FILL
        canvas.save(); canvas.translate(statusDx, if (compact && state == WearState.OFFLINE) -5f else 0f)
        val badgeColor = when (state) {
            WearState.WORN -> 0xFF168A32.toInt()
            WearState.NOT_WORN -> 0xFF526477.toInt()
            WearState.OFFLINE -> 0xFFEF4444.toInt()
            WearState.UNKNOWN -> 0xFF685A8B.toInt()
        }
        stroke(ink, 1.8f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        // A recognizable wearable silhouette remains present in every state.
        rect.set(33f, 15f, 47f, 33f)
        canvas.drawRoundRect(rect, 4f, 4f, paint)
        rect.set(36f, 10.5f, 44f, 15f)
        canvas.drawRoundRect(rect, 2f, 2f, paint)
        rect.set(36f, 33f, 44f, 37.5f)
        canvas.drawRoundRect(rect, 2f, 2f, paint)
        when (state) {
            WearState.WORN, WearState.NOT_WORN -> {
                if (state == WearState.WORN) {
                    canvas.drawLine(36.5f, 24f, 39.5f, 27f, paint)
                    canvas.drawLine(39.5f, 27f, 44.5f, 21f, paint)
                } else {
                    // Upward arrow indicates the band has been taken off.
                    canvas.drawLine(40f, 28f, 40f, 19f, paint)
                    canvas.drawLine(36.5f, 22.5f, 40f, 19f, paint)
                    canvas.drawLine(43.5f, 22.5f, 40f, 19f, paint)
                }
            }
            WearState.OFFLINE -> {
                canvas.drawLine(36f, 24f, 44f, 24f, paint)
            }
            WearState.UNKNOWN -> {
                paint.style = Paint.Style.FILL
                paint.color = ink
                paint.typeface = Typeface.DEFAULT_BOLD
                paint.textAlign = Paint.Align.CENTER
                paint.textSize = 12f
                canvas.drawText("?", 40f, 28f, paint)
            }
        }
        paint.style = Paint.Style.FILL
        paint.color = badgeColor
        canvas.drawCircle(47f, 34f, 3.5f, paint)
        if (state == WearState.OFFLINE) {
            paint.color = muted; paint.typeface = Typeface.DEFAULT
            paint.textAlign = if (compact) Paint.Align.CENTER else Paint.Align.LEFT
            paint.textSize = if (compact) 9f else 11f
            val label = context.getString(R.string.wear_header_offline)
            val maxWidth = if (compact) 44f else 38f
            if (paint.measureText(label) > maxWidth) paint.textSize *= maxWidth / paint.measureText(label)
            canvas.drawText(label, if (compact) 40f else 54f, if (compact) 47f else 28f, paint)
        }
        paint.strokeCap = Paint.Cap.BUTT
        paint.strokeJoin = Paint.Join.MITER
        if (activityRunning) {
            // #801: a band activity runs – small orange marker on the status, the logo carries the main signal
            paint.style = Paint.Style.FILL; paint.color = 0xFFFFFFFF.toInt(); canvas.drawCircle(50f, 14f, 6f, paint)
            paint.color = ACTIVITY; canvas.drawCircle(50f, 14f, 4.5f, paint)
        }
        canvas.restore()
        canvas.save(); canvas.translate(batteryDx, 0f)
        // #801: one battery with the percentage inside; the fill colour shows the level (green / orange / red),
        // grey for a stale value, a dash without a value. The phone battery is never shown here.
        val percent = batteryPercent
        val level = batteryLevelColor(percent, batteryStale, muted)
        stroke(if (percent == null || batteryStale) muted else level, 1.7f)
        rect.set(58f, 14f, 92f, 34f); canvas.drawRoundRect(rect, 4f, 4f, paint)
        paint.style = Paint.Style.FILL; rect.set(93f, 20f, 96f, 28f); canvas.drawRoundRect(rect, 1f, 1f, paint)
        if (percent != null) {
            paint.alpha = 70
            rect.set(60.5f, 16.5f, 60.5f + 29f * percent / 100f, 31.5f); canvas.drawRoundRect(rect, 2.5f, 2.5f, paint)
            paint.alpha = 255
        }
        innerText.color = if (percent == null || batteryStale) muted else ink
        if (batteryCharging) {
            // bolt inside the body (design/status-icons/charging-percent-reference.svg), percentage moved left
            paint.style = Paint.Style.FILL; paint.color = BOLT
            canvas.save(); canvas.translate(58f - 1.5f * 0.74f, 14f - 3.5f * 0.95f); canvas.scale(0.74f, 0.95f)
            canvas.drawPath(boltPath, paint); canvas.restore()
            percent?.let { canvas.drawText("$it%", 70f, 28.5f, innerText) } // unknown level: bolt only, no made-up number
        } else canvas.drawText(percent?.let { "$it%" } ?: "–", 75f, 28.5f, innerText)
        canvas.restore()
        drawGear(canvas, gearX, 24f)
        canvas.restore()
    }

    private fun drawGear(canvas: Canvas, cx: Float, cy: Float) {
        stroke(ink, 1.8f)
        canvas.drawCircle(cx, cy, 6.5f, paint)
        canvas.drawCircle(cx, cy, 3f, paint)
        for (i in 0 until 8) {
            val a = Math.toRadians(i * 45.0)
            val c = Math.cos(a).toFloat(); val sn = Math.sin(a).toFloat()
            canvas.drawLine(cx + 6.5f * c, cy + 6.5f * sn, cx + 9.5f * c, cy + 9.5f * sn, paint)
        }
    }

    private fun stroke(color: Int, width: Float) {
        paint.style = Paint.Style.STROKE; paint.color = color; paint.strokeWidth = width
    }

    internal data class Colors(val background: Int, val status: Int)

    companion object {
        const val TAG = "wearable_status_button"
        private val INK = 0xFF31165B.toInt()
        /**
         * #934: Only the band battery display uses this palette. Missing or stale data stay neutral.
         * 30% remains green; 29% starts yellow and 11% reaches orange; 10% and below are red.
         */
        internal fun batteryLevelColor(percent: Int?, stale: Boolean, neutral: Int): Int {
            if (percent == null || percent !in 0..100 || stale) return neutral
            if (percent <= 10) return LOW
            if (percent >= 30) return HIGH
            val fraction = (29 - percent) / 18f
            val yellow = 0xFFFACC15.toInt()
            val orange = MID
            fun channel(shift: Int): Int {
                val start = (yellow ushr shift) and 0xFF
                val end = (orange ushr shift) and 0xFF
                return (start + (end - start) * fraction).toInt().coerceIn(0, 255)
            }
            return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
        }

        private val HIGH = 0xFF16A34A.toInt()
        private val BOLT = 0xFFFFD43B.toInt() // yellow bolt reads on green, orange and red fills
        private val MID = 0xFFEA580C.toInt()
        private val ACTIVITY = 0xFFEA580C.toInt()
        private val LOW = 0xFFD33D46.toInt()
        private val MUTED = 0xFF8990A0.toInt()
        private val COLORS = mapOf(
            WearState.WORN to Colors(0xFFE3F7E8.toInt(), 0xFF259A37.toInt()),
            WearState.NOT_WORN to Colors(0xFFFFF2D4.toInt(), 0xFFE69B00.toInt()),
            WearState.OFFLINE to Colors(0xFFECEBF2.toInt(), 0xFF8990A0.toInt()),
            WearState.UNKNOWN to Colors(0xFFEEE3FF.toInt(), 0xFF7450A8.toInt())
        )
        /** Dark theme: the app's tinted surface (AppPalette.tinted) for every state, brighter status colours. */
        internal val DARK_COLORS = mapOf(
            WearState.WORN to Colors(0xFF2B2443.toInt(), 0xFF34A84A.toInt()),
            WearState.NOT_WORN to Colors(0xFF2B2443.toInt(), 0xFFE69B00.toInt()),
            WearState.OFFLINE to Colors(0xFF2B2443.toInt(), 0xFF6E7487.toInt()),
            WearState.UNKNOWN to Colors(0xFF2B2443.toInt(), 0xFF8A63C9.toInt())
        )
    }
}

/**
 * The header control (#649): the drawn pill plus three invisible touch areas on top of it – band/connection, band
 * battery, settings – each at least 48 dp and with its own TalkBack label.
 */
internal class WearableStatusControl(context: Context) : android.widget.FrameLayout(context) {
    val drawing = WearableStatusButton(context)
    val statusZone = zone(TAG_STATUS)
    val batteryZone = zone(TAG_BATTERY)
    val settingsZone = zone(TAG_SETTINGS)
    private val zones = android.widget.LinearLayout(context).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
    private val density = resources.displayMetrics.density

    var compact: Boolean
        get() = drawing.compact
        set(value) { drawing.compact = value; layoutZones() }

    init {
        tag = WearableStatusButton.TAG
        addView(drawing, LayoutParams(-2, -1))
        listOf(statusZone, batteryZone, settingsZone).forEach { zones.addView(it) }
        addView(zones, LayoutParams(-1, -1))
        layoutZones()
    }

    private fun zone(name: String) = View(context).apply {
        tag = name
        isClickable = true
        isFocusable = true
        minimumHeight = (48 * resources.displayMetrics.density).toInt()
        background = android.util.TypedValue().let { tv ->
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            androidx.core.content.ContextCompat.getDrawable(context, tv.resourceId)
        }
    }

    private fun layoutZones() {
        val (a, b, c) = drawing.zoneUnits()
        listOf(statusZone to a, batteryZone to b, settingsZone to c).forEach { (v, units) ->
            v.layoutParams = android.widget.LinearLayout.LayoutParams((units * density).toInt(), -1)
        }
    }

    fun show(state: WearState, battery: WearableStatus.BatteryShown?, statusDescription: String, batteryDescription: String,
             settingsDescription: String) {
        drawing.show(state, battery)
        if (statusZone.contentDescription?.toString() != statusDescription) statusZone.contentDescription = statusDescription
        if (batteryZone.contentDescription?.toString() != batteryDescription) batteryZone.contentDescription = batteryDescription
        if (settingsZone.contentDescription?.toString() != settingsDescription) settingsZone.contentDescription = settingsDescription
    }

    companion object {
        const val TAG_STATUS = "wearable_zone_status"
        const val TAG_BATTERY = "wearable_zone_battery"
        const val TAG_SETTINGS = "wearable_zone_settings"
    }
}

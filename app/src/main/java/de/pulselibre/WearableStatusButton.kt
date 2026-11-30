package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/**
 * Combined band status, band battery and settings button of the header (#649), drawn after the approved designs
 * `design/assets/wearable-settings-battery-{worn,not-worn,offline,unknown}.svg` (viewBox 186 × 48). Example numbers of
 * the SVGs are not used: the percentage comes from stored device data or reads "–".
 * State is never shown by colour alone: every state has its own glyph (check, "!", crossed band, "?").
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
     * Phones narrower than 412 dp (e.g. S10, 360 dp): no band outline and tighter spacing (147 instead of 186 units),
     * otherwise the header title was cut ("PulsLib"). Status, battery, value and gear stay.
     */
    var compact: Boolean = false
        set(value) { field = value; requestLayout(); invalidate() }

    private val density = resources.displayMetrics.density
    /**
     * The SVG colours are made for the light theme (light pill on the violet header). In the dark theme a light pill
     * was a glaring grey patch on the dark header: there the pill uses the app's tinted surface, ink and accent.
     */
    private val dark = AppPalette.of(context).dark
    private val ink = if (dark) AppPalette(true).ink else INK
    private val muted = if (dark) AppPalette(true).muted else MUTED
    private val divider = if (dark) DARK_DIVIDER else DIVIDER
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
        if (compact) Triple(48f, 48f, 48f) else Triple(56f, 50f, 46f) // owner 29.11.: less gap between battery and gear

    // Horizontal layout in design units; the full variant follows the SVG exactly.
    private val statusDx get() = if (compact) -20f else 0f
    private val batteryDx get() = if (compact) -12f else 0f // owner 29.11.: even spacing, no hole before the divider
    private val dividerX get() = if (compact) 101f else 106f
    private val gearX get() = if (compact) 124f else 127f
    private val designWidth get() = if (compact) 144f else 152f // 3 × 48 dp touch zones

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((designWidth * density).toInt(), (48 * density).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val s = height / 48f
        canvas.save()
        canvas.scale(s, s)
        val colors = (if (dark) DARK_COLORS else COLORS).getValue(state)
        paint.style = Paint.Style.FILL
        paint.color = colors.background
        rect.set(0f, 0f, designWidth, 48f); canvas.drawRoundRect(rect, 24f, 24f, paint)
        if (dark) {
            // Thin outline in the state colour keeps the pill readable against the dark header.
            stroke(colors.status, 1.2f); paint.alpha = 150
            rect.set(0.6f, 0.6f, designWidth - 0.6f, 47.4f); canvas.drawRoundRect(rect, 23.4f, 23.4f, paint)
            paint.alpha = 255
        }
        stroke(ink, 2.6f)
        if (!compact) {
            rect.set(13f, 9f, 30f, 39f); canvas.drawRoundRect(rect, 7f, 7f, paint)
            stroke(ink, 1.5f); canvas.drawLine(18f, 13f, 25f, 13f, paint); canvas.drawLine(18f, 35f, 25f, 35f, paint)
        }
        canvas.save(); canvas.translate(statusDx, 0f)
        // Material-Style C: state-coloured circular badge with a crisp white pictogram.
        // Keep the 48 dp touch zones, battery value, accessibility labels and state semantics unchanged.
        val badgeColor = when (state) {
            WearState.WORN -> 0xFF168A32.toInt()
            WearState.NOT_WORN -> 0xFF526477.toInt()
            WearState.OFFLINE -> 0xFF344456.toInt()
            WearState.UNKNOWN -> 0xFF685A8B.toInt()
        }
        paint.style = Paint.Style.FILL
        paint.color = badgeColor
        canvas.drawCircle(40f, 24f, 19f, paint)
        stroke(0xFFFFFFFF.toInt(), 2.7f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        when (state) {
            WearState.WORN, WearState.NOT_WORN -> {
                // Strap + screen: unmistakable wristband silhouette at small sizes.
                rect.set(34f, 14f, 46f, 34f)
                canvas.drawRoundRect(rect, 3f, 3f, paint)
                canvas.drawLine(37f, 10.5f, 43f, 10.5f, paint)
                canvas.drawLine(37f, 37.5f, 43f, 37.5f, paint)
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
                // Broken connection; no misleading Wi-Fi symbol for a BLE device.
                canvas.drawArc(32f, 16f, 48f, 32f, 210f, 120f, false, paint)
                canvas.drawLine(31f, 33f, 49f, 15f, paint)
            }
            WearState.UNKNOWN -> {
                paint.style = Paint.Style.FILL
                paint.color = 0xFFFFFFFF.toInt()
                paint.typeface = Typeface.DEFAULT_BOLD
                paint.textAlign = Paint.Align.CENTER
                paint.textSize = 23f
                canvas.drawText("?", 40f, 32f, paint)
            }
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
        val level = when {
            percent == null || batteryStale -> muted
            percent < WearableStatus.LOW_BATTERY_PERCENT -> LOW
            percent < 50 -> MID
            else -> HIGH
        }
        stroke(level, 2.2f)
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
        stroke(divider, 1.5f); canvas.drawLine(dividerX, 12f, dividerX, 36f, paint)
        drawGear(canvas, gearX, 24f)
        canvas.restore()
    }

    private fun drawGear(canvas: Canvas, cx: Float, cy: Float) {
        stroke(ink, 2.2f)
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
        private val HIGH = 0xFF16A34A.toInt()
        private val BOLT = 0xFFFFD43B.toInt() // yellow bolt reads on green, orange and red fills
        private val MID = 0xFFEA580C.toInt()
        private val ACTIVITY = 0xFFEA580C.toInt()
        private val LOW = 0xFFD33D46.toInt()
        private val MUTED = 0xFF8990A0.toInt()
        private val DIVIDER = 0xFFA899C1.toInt()
        private val COLORS = mapOf(
            WearState.WORN to Colors(0xFFE3F7E8.toInt(), 0xFF259A37.toInt()),
            WearState.NOT_WORN to Colors(0xFFFFF2D4.toInt(), 0xFFE69B00.toInt()),
            WearState.OFFLINE to Colors(0xFFECEBF2.toInt(), 0xFF8990A0.toInt()),
            WearState.UNKNOWN to Colors(0xFFEEE3FF.toInt(), 0xFF7450A8.toInt())
        )
        private val DARK_DIVIDER = 0xFF4A3F6B.toInt()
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

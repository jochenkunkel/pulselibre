package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Future
import kotlin.math.PI
import kotlin.math.sin
import de.pulselibre.datenaggregation.AggregationMetricPolicy
import de.pulselibre.datenaggregation.MetricKind

/** Local-only summaries of stored observations; no missing windows are filled or connected. */
class HistoryOverviewView(
    context: Context,
    /** (range, window offset, shown layout sections) -> snapshot; hidden sections need not be loaded. */
    private val load: (HistoryRange, Int, Set<String>, android.os.CancellationSignal) -> HistorySnapshot
) : LinearLayout(context) {
    /** Loader with window navigation that always loads every section. */
    constructor(context: Context, load: (HistoryRange, Int, Set<String>) -> HistorySnapshot) : this(context, { range, offset, sections, _ -> load(range, offset, sections) })
    constructor(context: Context, load: (HistoryRange, Int) -> HistorySnapshot) : this(context, { range, offset, _, _ -> load(range, offset) })
    /** Loader without window navigation (always the newest window). */
    constructor(context: Context, load: (HistoryRange) -> HistorySnapshot) : this(context, { range, _, _, _ -> load(range) })

    private val palette = AppPalette.of(context)
    private var selectedRange = HistoryRange.DAY
    /** 0 = newest window; n = n windows (of the selected range) back (#110). */
    private var selectedOffset = 0

    /** Which clock a series' time axis follows; the two are never merged into one series (#334). */
    internal enum class TimeBasis(val legend: String, val info: String, val emptyText: String) {
        PHONE_RECEIVED(
            "Zeitachse: Telefonzeit · Punkt: Median · Ring: Mittelwert (bei mehreren Werten) · Senkrechte Linie: Min–Max · Verbundene Linie: Mittelwert · Lücken: keine Messdaten",
            "Zeitstempel = Empfang auf dem Telefon.",
            "Keine Messdaten in diesem Zeitraum"),
        DEVICE_MEASURED(
            "Zeitachse: Messzeit des Bandes (aus FIT-Dateien) · Punkt: Median · Ring: Mittelwert (bei mehreren Werten) · Senkrechte Linie: Min–Max · Verbundene Linie: Mittelwert · Lücken: keine Messdaten",
            "Zeitstempel = vom Band gemessen (FIT-Datei), nicht der Empfang auf dem Telefon. Bei einem Teil der Werte ist die Zeit aus der Kurzform der Datei zurückgerechnet.",
            "Keine Band-Verlaufsdaten in diesem Zeitraum"),
        COMBINED(
            "Zeitachse: Band-Werte zur Messzeit, Live-Werte zur Empfangszeit · Punkt: Median · Ring: Mittelwert (bei mehreren Werten) · Senkrechte Linie: Min–Max · Verbundene Linie: Mittelwert · Lücken: keine Messdaten",
            "Live- und Band-Werte derselben Messgröße in einem Diagramm. Band-Werte stehen zur Messzeit des Bandes, Live-Werte zur Empfangszeit auf dem Telefon. Doppelte Band-Werte werden einmal gezählt; die Herkunft bleibt in der Tabelle sichtbar.",
            "Keine Messdaten in diesem Zeitraum")
    }

    private companion object {
        const val CHART_PREFS = "history_charts"
        const val HISTORY_LAYOUT_KEY = "history_layout_v1"
        const val ALL_DATA_KEY = HistoryMetricCatalog.ALL_DATA_SECTION
        /** Once the pulsing overlay is shown it stays this long, so it never just flickers (#948). */
        const val MIN_LOADING_VISIBLE_MS = 3_000L
        /** Loads that finish faster never show the overlay and are not delayed at all. */
        const val LOADING_OVERLAY_DELAY_MS = 400L
        /** Render a bounded batch of All Data rows after expansion, then append more only on request. */
        const val ALL_DATA_PAGE_SIZE = 100
        val worker: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor()
    }

    private var generation = 0
    private var currentLoad: Future<*>? = null
    private var currentCancellation: android.os.CancellationSignal? = null
    private var activeLoadRange: HistoryRange? = null
    private var activeLoadOffset: Int? = null
    private var activeLoadSections: Set<String>? = null
    private var requestInFlight = false
    /** False until the first snapshot was drawn: a silent refresh then still shows the overlay instead of a blank tab. */
    private var hasRendered = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var attached = true
    private var loadingOverlayVisible = false
    private var loadingStartedAtElapsedMs: Long? = null
    private var pendingOverlayReveal: Runnable? = null
    /** True only while the drawn pulse overlay is visible (not merely the pending text node). */
    internal val loadingOverlayShown: Boolean get() = loadingOverlayVisible
    private var loadingPulsePhase = 0f
    private var loadingPulseAnimator: android.animation.ValueAnimator? = null
    private var loadingLabelText = ""
    private val loadingVisibleRect = android.graphics.Rect()
    private val loadingScreenLocation = IntArray(2)
    private val loadingPanelRect = RectF()
    private val loadingLogo = PulseLogoView(context, outline = false).apply { activityRunning = true }
    private val loadingLogoSize = dp(154)
    private val loadingScrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.background
        alpha = 224
    }
    private val loadingCardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.card }
    private val loadingCardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.tinted
        style = Paint.Style.STROKE
        strokeWidth = dp(1).toFloat()
    }
    private val loadingTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.ink
        textAlign = Paint.Align.CENTER
        textSize = android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_SP, 18f, resources.displayMetrics
        )
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    init {
        orientation = VERTICAL
        // The first History request has no chart content yet; leave enough area for its centered overlay.
        minimumHeight = dp(360)
        loadingLogo.measure(
            MeasureSpec.makeMeasureSpec(loadingLogoSize, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(loadingLogoSize, MeasureSpec.EXACTLY)
        )
        loadingLogo.layout(0, 0, loadingLogoSize, loadingLogoSize)
    }

    /**
     * Live-data hook: only a window that reaches up to now can gain new values, so past windows are never reloaded.
     * Runs silently (no loading overlay) and keeps the current charts until the new result is ready.
     */
    fun refreshLive() {
        if (selectedOffset != 0) return
        refresh(silent = true)
    }

    private fun visibleSections(): Set<String> = historyLayout().filter { it.visible }.map { it.key }.toSet()

    /** Loads off the UI thread; only the newest request may render (#79). [silent]: no overlay, no minimum display time. */
    fun refresh(silent: Boolean = false) {
        val range = selectedRange
        val offset = selectedOffset
        val sections = visibleSections()
        if (requestInFlight) {
            if (activeLoadRange == range && activeLoadOffset == offset && activeLoadSections == sections) {
                // Live polling must not keep cancelling an expensive range query before it can finish.
                return
            }
            currentCancellation?.cancel()
            currentLoad?.cancel(true)
        }
        val token = ++generation
        activeLoadRange = range
        activeLoadOffset = offset
        activeLoadSections = sections
        requestInFlight = true
        if (!silent || !hasRendered) showLoading()
        val cancellation = android.os.CancellationSignal()
        currentCancellation = cancellation
        currentLoad = worker.submit {
            val snapshot = try { load(range, offset, sections, cancellation) } catch (_: android.os.OperationCanceledException) { return@submit } catch (_: Exception) { null }
            if (cancellation.isCanceled) return@submit
            if (Thread.currentThread().isInterrupted) return@submit
            mainHandler.post {
                if (silent && !loadingOverlayVisible) { if (token == generation) finishLoadNow(snapshot) }
                else finishLoadAfterMinimumVisibleTime(token, snapshot)
            }
        }
    }

    private fun finishLoadAfterMinimumVisibleTime(token: Int, snapshot: HistorySnapshot?) {
        if (token != generation) return
        cancelOverlayReveal()
        if (!loadingOverlayVisible) { finishLoadNow(snapshot); return }
        if (!attached) {
            requestInFlight = false
            activeLoadRange = null
            activeLoadOffset = null
            return
        }
        val startedAt = loadingStartedAtElapsedMs ?: android.os.SystemClock.elapsedRealtime()
        val remaining = MIN_LOADING_VISIBLE_MS - (android.os.SystemClock.elapsedRealtime() - startedAt)
        if (remaining > 0) {
            mainHandler.postDelayed({
                if (token == generation) finishLoadNow(snapshot)
            }, remaining)
        } else {
            finishLoadNow(snapshot)
        }
    }

    private fun finishLoadNow(snapshot: HistorySnapshot?) {
        requestInFlight = false
        activeLoadRange = null
        activeLoadOffset = null
        currentLoad = null
        currentCancellation = null
        if (!attached) return
        if (snapshot == null) showFailure() else render(snapshot)
    }

    /** Same result as [refresh] but on the caller's thread; for deterministic tests only. */
    internal fun refreshSynchronously() {
        generation++
        currentCancellation?.cancel()
        currentLoad?.cancel(true)
        requestInFlight = false
        activeLoadRange = null
        activeLoadOffset = null
        val snapshot = try { load(selectedRange, selectedOffset, visibleSections(), android.os.CancellationSignal()) } catch (_: Exception) { null }
        if (snapshot == null) showFailure() else render(snapshot)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); attached = true }
    override fun onDetachedFromWindow() {
        attached = false
        generation++
        currentCancellation?.cancel()
        currentLoad?.cancel(true)
        currentLoad = null
        requestInFlight = false
        activeLoadRange = null
        activeLoadOffset = null
        cancelOverlayReveal()
        hideLoadingOverlay()
        super.onDetachedFromWindow()
    }

    /** Draw above the complete History tab while leaving its range and date controls interactive. */
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!loadingOverlayVisible || width <= 0 || height <= 0) return

        val visible = getGlobalVisibleRect(loadingVisibleRect)
        getLocationOnScreen(loadingScreenLocation)
        val top = if (visible) (loadingVisibleRect.top - loadingScreenLocation[1]).coerceIn(0, height) else 0
        val bottom = if (visible) (loadingVisibleRect.bottom - loadingScreenLocation[1]).coerceIn(0, height) else height
        if (bottom <= top) return

        val save = canvas.save()
        canvas.clipRect(0f, top.toFloat(), width.toFloat(), bottom.toFloat())
        canvas.drawRect(0f, top.toFloat(), width.toFloat(), bottom.toFloat(), loadingScrimPaint)
        val centerX = width / 2f
        val centerY = (top + bottom) / 2f
        val panelWidth = (width - dp(32)).coerceAtMost(dp(340)).coerceAtLeast(dp(220)).toFloat()
        val panelHeight = dp(286).toFloat()
        loadingPanelRect.set(centerX - panelWidth / 2f, centerY - panelHeight / 2f,
            centerX + panelWidth / 2f, centerY + panelHeight / 2f)
        val radius = dp(24).toFloat()
        canvas.drawRoundRect(loadingPanelRect, radius, radius, loadingCardPaint)
        canvas.drawRoundRect(loadingPanelRect, radius, radius, loadingCardStrokePaint)

        val pulse = (sin(loadingPulsePhase * 2f * PI.toFloat()) + 1f) / 2f
        val logoCenterY = centerY - dp(18)
        val scale = 0.96f + 0.07f * pulse
        loadingLogo.alpha = 0.82f + 0.18f * pulse
        canvas.save()
        canvas.translate(centerX, logoCenterY)
        canvas.scale(scale, scale)
        canvas.translate(-loadingLogoSize / 2f, -loadingLogoSize / 2f)
        loadingLogo.draw(canvas)
        canvas.restore()

        canvas.drawText(loadingLabelText, centerX, centerY + dp(100), loadingTextPaint)
        canvas.restoreToCount(save)
    }

    private fun startLoadingPulse() {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return
        loadingPulseAnimator?.cancel()
        loadingPulseAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_400L
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener {
                loadingPulsePhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun cancelOverlayReveal() {
        pendingOverlayReveal?.let(mainHandler::removeCallbacks)
        pendingOverlayReveal = null
    }

    private fun hideLoadingOverlay() {
        cancelOverlayReveal()
        loadingOverlayVisible = false
        loadingStartedAtElapsedMs = null
        loadingPulseAnimator?.cancel()
        loadingPulseAnimator = null
        loadingPulsePhase = 0f
        loadingLogo.alpha = 1f
        for (i in childCount - 1 downTo 0) {
            if (getChildAt(i).tag == "history_loading") removeViewAt(i)
        }
        invalidate()
    }

    /** Previous/next window of the selected range; limited to the locally cached 30 days. */
    private fun addWindowNavigation(snapshot: HistorySnapshot) {
        val maxOffset = selectedRange.maxOffset()
        if (maxOffset == 0 && selectedOffset == 0) return // 30 days: nothing to navigate
        val zone = ZoneId.systemDefault()
        val fmt = DateTimeFormatter.ofPattern(context.shortDatePattern(selectedRange == HistoryRange.DAY), context.displayLocale())
        fun step(label: String, description: String, enabled: Boolean, target: Int, tagName: String) =
            label(label, 20f, if (enabled) palette.accent else palette.muted, true).apply {
                gravity = Gravity.CENTER
                tag = tagName
                contentDescription = description
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.4f
                isClickable = enabled
                isFocusable = enabled
                background = GradientDrawable().apply { setColor(palette.tinted); cornerRadius = dp(12).toFloat() }
                if (enabled) setOnClickListener {
                    selectedOffset = target
                    refresh()
                }
            }
        val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(step("‹", context.getString(R.string.hv_window_previous), selectedOffset < maxOffset, selectedOffset + 1, "history_window_previous"),
            LayoutParams(dp(48), dp(48)))
        val title = if (selectedOffset == 0) context.getString(R.string.hv_window_current, fmt.format(snapshot.end.atZone(zone)))
            else "${fmt.format(snapshot.start.atZone(zone))} – ${fmt.format(snapshot.end.atZone(zone))}"
        row.addView(label(title, 13f, palette.ink, true).apply {
            gravity = Gravity.CENTER
            tag = "history_window_title"
            contentDescription = context.getString(R.string.hv_window_cd, title)
        }, LayoutParams(0, -2, 1f))
        row.addView(step("›", context.getString(R.string.hv_window_next), selectedOffset > 0, selectedOffset - 1, "history_window_next"),
            LayoutParams(dp(48), dp(48)))
        // free date choice inside the cached 30 days
        row.addView(android.widget.ImageView(context).apply {
            setImageDrawable(PlIcon.drawable(context, PlIcon.CALENDAR, 24, palette.accent))
            scaleType = android.widget.ImageView.ScaleType.CENTER; tag = "history_window_date"
            contentDescription = context.getString(R.string.hv_pick_date)
            isClickable = true; isFocusable = true
            background = GradientDrawable().apply { setColor(palette.tinted); cornerRadius = dp(12).toFloat() }
            setOnClickListener {
                val today = java.time.LocalDate.now(zone)
                val current = snapshot.end.atZone(zone).toLocalDate()
                android.app.DatePickerDialog(context, { _, y, m, d ->
                    selectedOffset = selectedRange.offsetForDate(java.time.LocalDate.of(y, m + 1, d), today)
                    refresh()
                }, current.year, current.monthValue - 1, current.dayOfMonth).apply {
                    datePicker.maxDate = System.currentTimeMillis()
                    datePicker.minDate = System.currentTimeMillis() - java.time.Duration.ofDays(29).toMillis()
                }.show()
            }
        }, LayoutParams(dp(48), dp(48)).apply { marginStart = dp(6) })
        addView(row, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun showLoading() {
        // All History database reads enter through refresh(), so every query gets the same overlay and timing gate.
        loadingLabelText = context.getString(R.string.hv_loading, DomainText.tr(context, selectedRange.label))
        // The text node appears at once; the pulsing overlay only if the load is still running after the delay.
        if (!loadingOverlayVisible && pendingOverlayReveal == null) {
            val reveal = Runnable {
                pendingOverlayReveal = null
                if (requestInFlight && attached && !loadingOverlayVisible) {
                    loadingOverlayVisible = true
                    loadingStartedAtElapsedMs = android.os.SystemClock.elapsedRealtime()
                    startLoadingPulse()
                    invalidate()
                }
            }
            pendingOverlayReveal = reveal
            mainHandler.postDelayed(reveal, LOADING_OVERLAY_DELAY_MS)
        }
        // Keep a live text node for accessibility and status checks; the centered overlay is drawn above it.
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            if (v is TextView && v.tag == "history_loading") {
                v.text = loadingLabelText
                invalidate()
                return
            }
        }
        addView(label(loadingLabelText, 12f, palette.muted).apply {
            tag = "history_loading"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        },
            0, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        invalidate()
    }

    private fun updateRangeSelection() {
        for (i in 0 until childCount) {
            val row = getChildAt(i) as? LinearLayout ?: continue
            if (row.tag != "history_range_row") continue
            for (j in 0 until row.childCount) {
                val button = row.getChildAt(j) as? TextView ?: continue
                val range = HistoryRange.entries.firstOrNull { button.tag == "history_range_${it.name}" } ?: continue
                val selected = range == selectedRange
                button.isSelected = selected
                button.setTextColor(if (selected) palette.card else palette.accent)
                button.contentDescription = DomainText.tr(context, range.label).let {
                    if (selected) context.getString(R.string.hv_range_selected_cd, it) else it
                }
                (button.background as? GradientDrawable)?.setColor(if (selected) palette.primary else palette.tinted)
            }
        }
    }

    private fun render(snapshot: HistorySnapshot) {
        hasRendered = true
        hideLoadingOverlay()
        removeAllViews()
        addView(label(context.getString(R.string.nav_history), DesignTokens.TAB_TITLE_SP, palette.ink, true).apply {
            DesignTokens.heading(this, DesignTokens.TAB_TITLE_SP, palette.ink)
        })
        addView(label(context.getString(R.string.hv_header), 12f, palette.muted),
            LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        snapshot.dataOriginNote?.let { note ->
            addView(label(note, 12f, palette.muted).apply { tag = "history_origin_note" },
                LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        val rangeRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            tag = "history_range_row"
        }
        HistoryRange.entries.forEach { range ->
            val selected = range == selectedRange
            val button = label(DomainText.tr(context, range.label), 12f, if (selected) palette.card else palette.accent, true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                isClickable = true
                isFocusable = true
                isSelected = selected
                tag = "history_range_${range.name}"
                contentDescription = DomainText.tr(context, range.label).let { if (selected) context.getString(R.string.hv_range_selected_cd, it) else it }
                background = GradientDrawable().apply {
                    setColor(if (selected) palette.primary else palette.tinted)
                    cornerRadius = dp(12).toFloat()
                }
                setOnClickListener {
                    if (selectedRange != range) {
                        selectedRange = range
                        selectedOffset = 0 // a new range starts at the newest window
                        updateRangeSelection()
                        refresh()
                    }
                }
            }
            rangeRow.addView(button, LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        }
        addView(rangeRow, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        addWindowNavigation(snapshot)
        // #810 step 5: say honestly where the chart shows means instead of single values
        snapshot.compactedBefore?.let { before ->
            val day = java.time.format.DateTimeFormatter.ofPattern("dd.MM.").withZone(java.time.ZoneId.systemDefault()).format(before)
            addView(label(context.getString(R.string.hv_compacted_note, day), 12f, palette.muted).apply { tag = "history_compacted_note" },
                LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        val resolution = HistoryResolution.forRange(snapshot.range)
        // #763: one chart per measure; live and band values share it (origin stays in the table above and in the DB).
        // #764: each chart folds in and out; the choice is kept across restarts.
        // Owner 29.11.: order and visibility of the sections are user-defined, like "Startseite anpassen" (no favourites).
        val entries = historyLayout()
        entries.filter { it.visible }.forEach { e ->
            if (e.key == ALL_DATA_KEY) { allDataCard(snapshot); return@forEach }
            val spec = HistoryMetricCatalog.SPECS.firstOrNull { it.key == e.key } ?: return@forEach
            val points = seriesFor(spec, snapshot)
            val chartSeries = snapshot.chartSeries?.get(spec.key)
            if ((chartSeries?.count ?: points.size) == 0 && !spec.alwaysShown) return@forEach
            addView(specCard(spec, points, chartSeries, snapshot, resolution), LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }
        if (entries.none { it.visible }) addView(label(context.getString(R.string.hv_all_hidden), 13f, palette.muted), LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        addView(label(context.getString(R.string.hv_customize), 13f, palette.accent, true).apply {
            tag = "history_customize"; gravity = Gravity.CENTER; minimumHeight = dp(48)
            isClickable = true; isFocusable = true
            contentDescription = context.getString(R.string.hv_customize_cd)
            setOnClickListener {
                showDashboardCustomize(context, entries,
                    // Hidden sections are not loaded, so a newly shown one needs a fresh read instead of a re-render.
                    onSave = { saved -> chartPrefs.edit().putString(HISTORY_LAYOUT_KEY, DashboardLayout.encode(saved)).commit(); refresh() },
                    onReset = { chartPrefs.edit().remove(HISTORY_LAYOUT_KEY).commit(); refresh() },
                    title = R.string.hv_customize, note = context.getString(R.string.hv_customize_note), favorites = false,
                    nameOf = { key -> if (key == ALL_DATA_KEY) context.getString(R.string.ht_title)
                        else HistoryMetricCatalog.SPECS.firstOrNull { it.key == key }?.let { DomainText.tr(context, it.title) } ?: key })
            }
        }, LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(8) })
        // The scientific trend block now lives in the main tab "Analysen" (#227).
    }

    /**
     * One table for live (phone) and imported (band) data: a row per day, source and measure, newest day first.
     * Sources keep their own clock and are never merged; the caption says which time each source uses.
     */
    private fun historyLayout(): List<DashboardLayout.Entry> = DashboardLayout.resolve(
        DashboardLayout.decode(chartPrefs.getString(HISTORY_LAYOUT_KEY, null)), listOf(ALL_DATA_KEY) + HistoryMetricCatalog.SPECS.map { it.key })

    private fun allDataCard(snapshot: HistorySnapshot) {
        val rows = snapshot.allData
        val locale = context.resources.configuration.locales[0]
        val dayFormat = java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.SHORT).withLocale(locale)
        val number = java.text.NumberFormat.getInstance(locale).apply { maximumFractionDigits = 1 }
        val invalidRows = rows.count { it.invalid > 0 }
        fun isCounter(row: UnifiedDaySummary): Boolean = when (row.origin) {
            MeasurementOrigin.BAND -> AggregationMetricPolicy.fitKind(row.metric) == MetricKind.COUNTER
            MeasurementOrigin.LIVE -> AggregationMetricPolicy.liveKind(row.metric) == MetricKind.COUNTER
            MeasurementOrigin.IMPORT -> false // legacy imports have no source-specific metric contract
        }
        fun timestampOriginNote(row: UnifiedDaySummary): String? {
            if (row.origin != MeasurementOrigin.BAND) return null
            val origins = row.timestampOrigins
            return listOfNotNull(
                origins.reconstructedTs16.takeIf { it > 0 }?.let { context.getString(R.string.ht_timestamp_origin_ts16, it) },
                origins.reconstructedCompressed.takeIf { it > 0 }?.let { context.getString(R.string.ht_timestamp_origin_compressed, it) },
                origins.unknown.takeIf { it > 0 }?.let { context.getString(R.string.ht_timestamp_origin_unknown, it) }
            ).joinToString("; ").takeIf { it.isNotEmpty() }
        }
        fun cell(text: String, weight: Float, bold: Boolean = false, color: Int = palette.ink, align: Int = Gravity.START) =
            label(text, 11f, color, bold).apply { gravity = align }.also { it.layoutParams = LinearLayout.LayoutParams(0, -2, weight) }
        fun line(cells: List<TextView>, description: String? = null) = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(5), 0, dp(5))
            minimumHeight = dp(28)
            cells.forEach { addView(it) }
            if (description != null) { contentDescription = description; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                cells.forEach { it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO } }
        }
        val body = LinearLayout(context).apply { orientation = VERTICAL; tag = "history_all_data_body" }
        var loadedRows = 0
        var pageStatus: TextView? = null
        var loadNext: TextView? = null
        lateinit var appendNextPage: () -> Unit
        val tile = FoldTiles.create(context, "history_all_data", context.getString(R.string.ht_title),
            openByDefault = false, level = FoldTiles.Level.GROUP, tag = "history_all_data",
            onToggle = { _, opened -> if (opened && loadedRows == 0) appendNextPage() })
        tile.body.addView(body, LinearLayout.LayoutParams(-1, -2))
        addView(tile.root, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        addView(label(context.getString(R.string.ht_summary, rows.size, invalidRows), 11f, palette.muted).apply {
            tag = "history_all_data_status"
        }, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        addView(label(context.getString(R.string.ht_note), 11f, palette.muted).apply { tag = "history_all_data_note" },
            LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        if (rows.any(::isCounter)) {
            addView(label(context.getString(R.string.ht_counter_mean_note), 11f, palette.muted).apply {
                tag = "history_all_data_counter_note"
            }, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }

        val offsetMs = ZoneId.systemDefault().rules.getOffset(snapshot.end).totalSeconds * 1000L
        appendNextPage = {
            if (rows.isEmpty()) {
                if (body.childCount == 0) body.addView(label(context.getString(R.string.ht_empty), 14f, palette.muted),
                    LayoutParams(-1, -2).apply { topMargin = dp(10); bottomMargin = dp(6) })
            } else {
                if (body.childCount == 0) {
                    body.addView(line(listOf(
                        cell(context.getString(R.string.ht_col_date), 1.0f, true, palette.muted),
                        cell(context.getString(R.string.ht_col_source) + " · " + context.getString(R.string.ht_col_metric), 1.9f, true, palette.muted),
                        cell(context.getString(R.string.ht_col_count), 0.9f, true, palette.muted, Gravity.END),
                        cell(context.getString(R.string.ht_col_range), 1.3f, true, palette.muted, Gravity.END),
                        cell(context.getString(R.string.ht_col_mean), 0.9f, true, palette.muted, Gravity.END))).apply {
                        tag = "history_all_data_columns"
                    }, LayoutParams(-1, -2).apply { topMargin = dp(8) })
                    pageStatus = label("", 11f, palette.muted).apply { tag = "history_all_data_page_status" }
                    body.addView(pageStatus, LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(4) })
                }
                loadNext?.let(body::removeView)
                val end = minOf(loadedRows + ALL_DATA_PAGE_SIZE, rows.size)
                rows.subList(loadedRows, end).forEach { row ->
                    val source = context.getString(when (row.origin) {
                        MeasurementOrigin.BAND -> R.string.ht_src_band
                        MeasurementOrigin.LIVE -> R.string.ht_src_phone
                        MeasurementOrigin.IMPORT -> R.string.ht_src_import
                    })
                    val metric = metricLabel(row.metric)?.let { context.getString(it) }
                        ?: indexedMetricLabel(row.metric) ?: "${row.metric} (${row.unit})"
                    val day = dayFormat.format(java.time.LocalDate.ofEpochDay(row.dayIndex))
                    val noValid = row.count == 0
                    val range = if (noValid) "–" else "${number.format(row.minimum)}–${number.format(row.maximum)}"
                    // Profile codes (sleep level, SpO2 mode/confidence, activity type) are categories: a mean is meaningless.
                    val mean = if (noValid || row.unit == "profile_code" || isCounter(row)) "–" else number.format(row.mean)
                    val invalidNote = if (row.invalid > 0) context.getString(R.string.ht_invalid, row.invalid) else null
                    val qualityNotes = listOfNotNull(invalidNote, timestampOriginNote(row)).joinToString("\n")
                    val rowLabel = if (qualityNotes.isEmpty()) "$source · $metric" else "$source · $metric\n$qualityNotes"
                    val description = context.getString(R.string.ht_row_cd, day, source, metric, row.count, range, mean) +
                        (qualityNotes.takeIf { it.isNotEmpty() }?.let { ", $it" } ?: "")
                    body.addView(line(listOf(
                        cell(day, 1.0f),
                        cell(rowLabel, 1.9f),
                        cell(row.count.toString(), 0.9f, align = Gravity.END),
                        cell(range, 1.3f, align = Gravity.END),
                        cell(mean, 0.9f, align = Gravity.END)),
                        description).apply { tag = "history_all_data_row" }, LayoutParams(-1, -2))
                }
                loadedRows = end
                pageStatus?.text = context.getString(R.string.ht_page_status, loadedRows, rows.size, invalidRows)
                if (loadedRows < rows.size) {
                    val nextCount = minOf(ALL_DATA_PAGE_SIZE, rows.size - loadedRows)
                    loadNext = label(context.getString(R.string.ht_load_next, nextCount), 12f, palette.accent, true).apply {
                        tag = "history_all_data_more"
                        minHeight = dp(48)
                        gravity = Gravity.CENTER
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { appendNextPage() }
                    }
                    body.addView(loadNext, LayoutParams(-1, -2).apply { topMargin = dp(4) })
                } else {
                    loadNext = null
                }
            }
        }
        if (tile.isOpen) appendNextPage()
    }

    /** #875: array element metrics stored as `<family>_<index>`; shown with the index as stored (0-based). */
    private fun indexedMetricLabel(metric: String): String? {
        val index = metric.substringAfterLast('_').toIntOrNull() ?: return null
        val res = when (metric.substringBeforeLast('_') + "_") {
            "monitoring_info_activity_type_" -> R.string.ht_mf_mi_activity_type
            "monitoring_info_cycles_to_distance_" -> R.string.ht_mf_mi_cyc_dist
            "monitoring_info_cycles_to_calories_" -> R.string.ht_mf_mi_cyc_kcal
            "time_in_hr_zone_" -> R.string.ht_mf_hr_zone_time
            "hr_zone_high_boundary_" -> R.string.ht_mf_hr_zone_upper
            else -> return null
        }
        return context.getString(res, index)
    }

    /** Readable name of a stored metric key; null for keys this version does not know (shown as stored). */
    private fun metricLabel(metric: String): Int? = when (metric) {
        "heart_rate", "bpm" -> R.string.ht_metric_pulse
        "resting_bpm" -> R.string.ht_m_resting
        "spo2_percent" -> R.string.ht_metric_spo2
        "steps" -> R.string.ht_m_steps
        "goal" -> R.string.ht_m_goal
        "total" -> R.string.ht_m_kcal_total
        "active" -> R.string.ht_m_kcal_active
        "moderate" -> R.string.ht_m_min_moderate
        "vigorous" -> R.string.ht_m_min_vigorous
        "rr_ms" -> R.string.ht_m_rr
        "stress" -> R.string.ht_m_stress
        "body_battery" -> R.string.ht_m_battery
        "breaths_per_min", "respiration" -> R.string.ht_m_breath
        // #696: band metrics from FIT (Garmin profile 21.222.0)
        "spo2" -> R.string.ht_metric_spo2
        "spo2_confidence" -> R.string.ht_m_spo2_confidence
        "spo2_measurement_mode" -> R.string.ht_m_spo2_mode
        "sleep_level" -> R.string.ht_m_sleep_level
        "skin_temperature_deviation" -> R.string.ht_m_skin_dev
        "skin_temperature_7_day_deviation" -> R.string.ht_m_skin_dev7
        "monitoring_cycles" -> R.string.ht_m_cycles
        "monitoring_activity_type", "monitoring_current_activity_type" -> R.string.ht_m_activity_type
        "monitoring_intensity_code" -> R.string.ht_m_intensity_code
        // #150
        "hrv" -> R.string.ht_m_hrv
        "hrv_weekly_average" -> R.string.ht_m_hrv_week
        "hrv_last_night_average" -> R.string.ht_m_hrv_night
        "hrv_last_night_5_min_high" -> R.string.ht_m_hrv_night_high
        "hrv_baseline_low_upper" -> R.string.ht_m_hrv_base_low_upper
        "hrv_baseline_balanced_lower" -> R.string.ht_m_hrv_base_bal_lower
        "hrv_baseline_balanced_upper" -> R.string.ht_m_hrv_base_bal_upper
        "hrv_status" -> R.string.ht_m_hrv_status
        // #875 K2–K5 (Garmin FIT SDK profile 21.223.0)
        "monitoring_info_resting_metabolic_rate" -> R.string.ht_m_rmr
        "monitoring_distance" -> R.string.ht_m_mon_distance
        "monitoring_duration" -> R.string.ht_m_mon_duration
        "zone_hr_calc_type" -> R.string.ht_m_zone_hr_calc
        "zone_max_heart_rate" -> R.string.ht_m_zone_max_hr
        "zone_resting_heart_rate" -> R.string.ht_m_zone_rest_hr
        "zone_threshold_heart_rate" -> R.string.ht_m_zone_thr_hr
        "zone_power_calc_type" -> R.string.ht_m_zone_pwr_calc
        "zone_functional_threshold_power" -> R.string.ht_m_zone_ftp
        "sleep_assessment_combined_awake_score" -> R.string.ht_m_sa_comb_awake
        "sleep_assessment_awake_time_score" -> R.string.ht_m_sa_awake_time
        "sleep_assessment_awakenings_count_score" -> R.string.ht_m_sa_awakenings_score
        "sleep_assessment_deep_score" -> R.string.ht_m_sa_deep
        "sleep_assessment_duration_score" -> R.string.ht_m_sa_duration
        "sleep_assessment_light_score" -> R.string.ht_m_sa_light
        "sleep_assessment_overall_score" -> R.string.ht_m_sa_overall
        "sleep_assessment_quality_score" -> R.string.ht_m_sa_quality
        "sleep_assessment_recovery_score" -> R.string.ht_m_sa_recovery
        "sleep_assessment_rem_score" -> R.string.ht_m_sa_rem
        "sleep_assessment_restlessness_score" -> R.string.ht_m_sa_restless
        "sleep_assessment_interruptions_score" -> R.string.ht_m_sa_interruptions
        "sleep_assessment_awakenings" -> R.string.ht_m_sa_awakenings
        "sleep_assessment_average_stress" -> R.string.ht_m_sa_stress
        "nap_start_time" -> R.string.ht_m_nap_start
        "nap_end_time" -> R.string.ht_m_nap_end
        "nap_feedback" -> R.string.ht_m_nap_feedback
        "nap_is_deleted" -> R.string.ht_m_nap_deleted
        "nap_source" -> R.string.ht_m_nap_source
        "resting_heart_rate" -> R.string.ht_m_resting
        "current_day_resting_heart_rate" -> R.string.ht_m_resting_today
        "active_calories" -> R.string.ht_m_kcal_active
        "active_time" -> R.string.ht_m_active_time
        "moderate_activity_minutes" -> R.string.ht_m_min_moderate
        "vigorous_activity_minutes" -> R.string.ht_m_min_vigorous
        "activity_avg_heart_rate" -> R.string.ht_m_act_avg_hr
        "activity_max_heart_rate" -> R.string.ht_m_act_max_hr
        "activity_calories" -> R.string.ht_m_act_kcal
        "activity_duration" -> R.string.ht_m_act_duration
        "activity_sport" -> R.string.ht_m_act_sport
        "activity_sub_sport" -> R.string.ht_m_act_sub_sport
        "activity_timer_time" -> R.string.ht_m_act_timer
        "activity_distance" -> R.string.ht_m_act_distance
        "activity_avg_speed" -> R.string.ht_m_act_speed
        "activity_training_effect" -> R.string.ht_m_act_te
        "activity_anaerobic_training_effect" -> R.string.ht_m_act_te_an
        "activity_metabolic_calories" -> R.string.ht_m_act_met_kcal
        "activity_lap_count" -> R.string.ht_m_act_laps
        "activity_total_ascent" -> R.string.ht_m_activity_total_ascent
        "activity_total_descent" -> R.string.ht_m_activity_total_descent
        "activity_avg_cadence" -> R.string.ht_m_activity_avg_cadence
        "activity_max_cadence" -> R.string.ht_m_activity_max_cadence
        "activity_max_speed" -> R.string.ht_m_activity_max_speed
        "activity_moving_time" -> R.string.ht_m_activity_moving_time
        "activity_avg_spo2" -> R.string.ht_m_activity_avg_spo2
        "activity_avg_stress" -> R.string.ht_m_activity_avg_stress
        "activity_avg_respiration_rate" -> R.string.ht_m_activity_avg_respiration_rate
        "activity_max_respiration_rate" -> R.string.ht_m_activity_max_respiration_rate
        "activity_sdrr_hrv" -> R.string.ht_m_activity_sdrr_hrv
        "activity_rmssd_hrv" -> R.string.ht_m_activity_rmssd_hrv
        "activity_avg_step_length" -> R.string.ht_m_activity_avg_step_length
        "activity_total_cycles" -> R.string.ht_m_activity_total_cycles
        "lap_start_time" -> R.string.ht_m_lap_start_time
        "lap_elapsed_time" -> R.string.ht_m_lap_elapsed_time
        "lap_timer_time" -> R.string.ht_m_lap_timer_time
        "lap_distance" -> R.string.ht_m_lap_distance
        "lap_calories" -> R.string.ht_m_lap_calories
        "lap_avg_heart_rate" -> R.string.ht_m_lap_avg_heart_rate
        "lap_max_heart_rate" -> R.string.ht_m_lap_max_heart_rate
        "lap_avg_cadence" -> R.string.ht_m_lap_avg_cadence
        "lap_avg_speed" -> R.string.ht_m_lap_avg_speed
        "lap_total_ascent" -> R.string.ht_m_lap_total_ascent
        "lap_total_descent" -> R.string.ht_m_lap_total_descent
        "activity_avg_altitude" -> R.string.ht_m_activity_avg_altitude
        "activity_min_altitude" -> R.string.ht_m_activity_min_altitude
        "activity_max_altitude" -> R.string.ht_m_activity_max_altitude
        "lap_min_altitude" -> R.string.ht_m_lap_min_altitude
        "lap_max_altitude" -> R.string.ht_m_lap_max_altitude
        "lap_max_speed" -> R.string.ht_m_lap_max_speed
        "lap_metabolic_calories" -> R.string.ht_m_lap_metabolic_calories
        "lap_total_cycles" -> R.string.ht_m_lap_total_cycles
        "sleep_disruption_severity" -> R.string.ht_m_sleep_disruption
        "sleep_disruption_overnight_severity" -> R.string.ht_m_sleep_disruption_night
        "distance" -> R.string.ht_m_distance
        "speed" -> R.string.ht_m_speed
        "cadence" -> R.string.ht_m_cadence
        "power" -> R.string.ht_m_power
        else -> null
    }

    /** Why the band card is empty: read error (A6-29) or the date of the newest band measurement outside the window (#477). */
    private fun fitEmptyNote(snapshot: HistorySnapshot): String? = when {
        snapshot.fitReadFailed -> context.getString(R.string.hv_fit_read_failed)
        snapshot.fitHeartRate.isEmpty() && snapshot.fitNewest != null -> context.getString(R.string.hv_fit_newest,
            java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM)
                .withLocale(context.resources.configuration.locales[0]).withZone(java.time.ZoneId.systemDefault()).format(snapshot.fitNewest))
        else -> null
    }

    /** Cards switched to "Verteilung" (#219). The view re-renders on every new reading; the mode must survive that. */
    private val densityTitles = mutableSetOf<String>()
    private val safeTitles = mutableSetOf<String>()

    private fun metricCard(
        title: String,
        unit: String,
        points: List<HistoryPoint>,
        pointCount: Int,
        chartSeries: HistoryChartSeries?,
        snapshot: HistorySnapshot,
        hardMaximum: Int,
        accent: Int,
        resolution: HistoryResolution,
        basis: TimeBasis = TimeBasis.PHONE_RECEIVED,
        emptyNote: String? = null,
        /** Where the shown values come from (e.g. normal band history vs. activity recordings); shown with data only. */
        sourceNote: String? = null,
        /** #764: fold toggle shown in the heading; null = not collapsible. */
        onCollapse: (() -> Unit)? = null
    ): LinearLayout {
        val buckets = chartSeries?.buckets ?: aggregateHistoryPoints(points, snapshot.start, snapshot.end, resolution)
        // Fit the vertical range to the observed data (e.g. SpO₂ 89–100 % no longer squeezed into the top of 0–100).
        // #1032: proprietary 0–100 device scales (stress, Body Battery) always show the full scale, otherwise a low day
        // reads like "0–40" and the position on the device scale is lost.
        val scale = if (buckets.isEmpty() || title in FULL_SCALE_TITLES) AxisScale(0, hardMaximum)
            else AxisScale.forData(buckets.minOf { it.minimum }, buckets.maxOf { it.maximum }, 0, hardMaximum,
                if (hardMaximum <= 100) 10 else 40)
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            FoldTiles.style(context, this, FoldTiles.Level.GROUP)
            tag = "history_series_$title"
        }
        val heading = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        onCollapse?.let { heading.addView(foldButton(title, true, it), LayoutParams(dp(48), dp(48))) }
        heading.addView(PlIcon.view(context, DashboardMetricIconView.iconFor(title), 20, accent), LayoutParams(dp(20), dp(20)).apply {
            marginEnd = dp(7)
        })
        heading.addView(label(DomainText.tr(context, title), DesignTokens.GROUP_TITLE_SP, palette.ink, true).apply {
            DesignTokens.heading(this, DesignTokens.GROUP_TITLE_SP, palette.ink)
        }, LayoutParams(0, -2, 1f))
        val infoButton = android.widget.FrameLayout(context).apply {
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.hv_info_cd, DomainText.tr(context, title))
            tag = "history_info_$title"
            setOnClickListener { showMetricInfo(title, unit, basis) }
            addView(PlIcon.view(context, PlIcon.INFO_SOURCE, 20, palette.indicator),
                android.widget.FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        }
        heading.addView(infoButton, LayoutParams(dp(48), dp(48)))
        card.addView(heading)
        card.addView(label(context.getString(R.string.hv_card_summary, pointCount, buckets.size, DomainText.tr(context, resolution.label), scale.minimum.toString(), scale.maximum.toString(), unit),
            12f, palette.muted), LayoutParams(-1, -2).apply { topMargin = dp(4) })
        val hasPoints = pointCount > 0
        if (hasPoints) sourceNote?.let { note ->
            card.addView(label(note, 12f, palette.ink).apply { tag = "history_source_note" }, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        if (!hasPoints) {
            card.addView(label(DomainText.tr(context, basis.emptyText), 14f, palette.muted),
                LayoutParams(-1, -2).apply { topMargin = dp(18); bottomMargin = dp(18) })
            emptyNote?.let { note ->
                card.addView(label(note, 12f, palette.ink).apply { tag = "history_empty_note" },
                    LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            // The explanatory caption stays even without data (consistent per card, see #182).
            card.addView(label(
                DomainText.tr(context, basis.legend), 11f, palette.muted
            ).apply { tag = "history_chart_legend"; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES },
                LayoutParams(-1, -2).apply { topMargin = dp(8) })
        } else {
            // #219: switch between the existing points view and the density ("Verteilung") view.
            val scatter = HistoryScatterChartView(context, buckets, pointCount, snapshot.start, snapshot.end,
                scale, accent, snapshot.range, resolution)
            val scatterLegend = label(
                DomainText.tr(context, basis.legend), 11f, palette.muted
            ).apply { tag = "history_chart_legend"; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }
            val densityLegend = label(HistoryDensityDetail.legend(Strings.of(context), false), 11f, palette.muted).apply {
                tag = "history_density_legend"; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES; visibility = View.GONE
            }
            val zone = ZoneId.systemDefault()
            var densityView: HistoryDensityChartView? = null
            val modes = LinearLayout(context).apply { orientation = HORIZONTAL; tag = "history_mode_$title" }
            fun styleMode(t: TextView, on: Boolean) { t.setTextColor(if (on) palette.accent else palette.muted); t.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL) }
            val pointsMode = TextView(context); val densityMode = TextView(context); val safeMode = TextView(context)
            listOf(pointsMode to "Punkte", densityMode to "Verteilung", safeMode to "Farbsicher").forEach { (t, name) ->
                val shown = DomainText.tr(context, name)
                t.text = shown; t.textSize = 12f; t.gravity = Gravity.CENTER; t.minimumHeight = dp(48); t.isClickable = true; t.isFocusable = true
                t.contentDescription = context.getString(R.string.hv_mode_cd, shown); t.tag = "history_mode_${name}_$title"
                modes.addView(t, LayoutParams(0, -2, 1f))
            }
            styleMode(pointsMode, true); styleMode(densityMode, false); styleMode(safeMode, false)
            val chartHost = android.widget.FrameLayout(context)
            chartHost.addView(scatter, android.widget.FrameLayout.LayoutParams(-1, dp(210)))
            pointsMode.setOnClickListener {
                densityTitles.remove(title); safeTitles.remove(title)
                styleMode(pointsMode, true); styleMode(densityMode, false); styleMode(safeMode, false)
                scatter.visibility = View.VISIBLE; densityView?.visibility = View.GONE
                scatterLegend.visibility = View.VISIBLE; densityLegend.visibility = View.GONE
            }
            fun showDensity(safe: Boolean) {
                densityTitles.add(title); if (safe) safeTitles.add(title) else safeTitles.remove(title)
                styleMode(pointsMode, false); styleMode(densityMode, !safe); styleMode(safeMode, safe)
                if (densityView == null) {
                    val binWidth = (scale.span / 20).coerceAtLeast(1)
                    val density = chartSeries?.let {
                        aggregateHistoryDensityFromCounts(it.valuesBySlot, snapshot.start, snapshot.end, resolution, scale, binWidth)
                    } ?: aggregateHistoryDensity(points, snapshot.start, snapshot.end, resolution, scale, binWidth)
                    densityView = HistoryDensityChartView(context, density, scale, zone) { index ->
                        val column = density.columns[index]
                        androidx.appcompat.app.AlertDialog.Builder(context).setTitle(context.getString(R.string.hv_density_title, DomainText.tr(context, title)))
                            .setMessage(if (chartSeries == null) HistoryDensityDetail.describe(Strings.of(context), column, points, unit, zone,
                                index == density.columns.lastIndex, context.resources.configuration.locales[0])
                                else HistoryDensityDetail.describe(Strings.of(context), column, unit, zone, context.resources.configuration.locales[0]))
                            .setPositiveButton(context.getString(R.string.action_close), null).show()
                    }
                    chartHost.addView(densityView, android.widget.FrameLayout.LayoutParams(-1, dp(210)))
                }
                densityView.colorSafe = safe
                densityLegend.text = HistoryDensityDetail.legend(Strings.of(context), safe)
                scatter.visibility = View.GONE; densityView.visibility = View.VISIBLE
                scatterLegend.visibility = View.GONE; densityLegend.visibility = View.VISIBLE
            }
            densityMode.setOnClickListener { showDensity(false) }
            safeMode.setOnClickListener { showDensity(true) }
            card.addView(modes, LayoutParams(-1, -2).apply { topMargin = dp(4) })
            card.addView(chartHost, LayoutParams(-1, -2))
            card.addView(scatterLegend, LayoutParams(-1, -2).apply { topMargin = dp(8) })
            card.addView(densityLegend, LayoutParams(-1, -2).apply { topMargin = dp(8) })
            if (title in safeTitles) safeMode.performClick() else if (title in densityTitles) densityMode.performClick()
        }
        return card
    }

    private val chartPrefs by lazy { context.getSharedPreferences(CHART_PREFS, Context.MODE_PRIVATE) }

    private fun isExpanded(spec: HistoryMetricCatalog.Spec): Boolean =
        try { chartPrefs.getBoolean("expanded_${spec.key}", spec.defaultExpanded) } catch (_: Exception) { spec.defaultExpanded }

    /** Live and band values of one measure; older snapshots without the unified read fall back to the separate series. */
    private fun seriesFor(spec: HistoryMetricCatalog.Spec, snapshot: HistorySnapshot): List<HistoryPoint> =
        snapshot.unified?.get(spec.key) ?: when (spec.key) {
            "heart_rate" -> (snapshot.heartRate + snapshot.fitHeartRate).sortedBy { it.receivedAt }
            "spo2" -> snapshot.oxygen
            else -> emptyList()
        }

    /** A chart card or, folded, only its heading; folding never re-reads data and builds the chart only when shown. */
    private fun specCard(spec: HistoryMetricCatalog.Spec, points: List<HistoryPoint>, chartSeries: HistoryChartSeries?, snapshot: HistorySnapshot,
                         resolution: HistoryResolution): View {
        val count = chartSeries?.count ?: points.size
        lateinit var current: View
        val toggle = {
            val now = !isExpanded(spec)
            try { chartPrefs.edit().putBoolean("expanded_${spec.key}", now).apply() } catch (_: Exception) {}
            val index = indexOfChild(current)
            val params = current.layoutParams
            current = specCard(spec, points, chartSeries, snapshot, resolution)
            if (index >= 0) { removeViewAt(index); addView(current, index, params) }
            current.findViewWithTag<View>("history_fold_${spec.title}")?.let { it.post { it.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED) } }
            Unit
        }
        current = if (isExpanded(spec)) {
            val bandOnly = if (chartSeries != null) {
                spec.key == "heart_rate" && (snapshot.liveHeartRateCount ?: 0) == 0 &&
                    ((snapshot.fitHeartRateCount ?: 0) > 0 || snapshot.fitReadFailed)
            } else snapshot.unified == null && spec.key == "heart_rate" && snapshot.heartRate.isEmpty() &&
                (snapshot.fitAvailable || snapshot.fitHeartRate.isNotEmpty() || snapshot.fitReadFailed)
            metricCard(spec.title, spec.unit, points, count, chartSeries, snapshot, spec.hardMaximum, accentFor(spec), resolution,
                if (bandOnly) TimeBasis.DEVICE_MEASURED else TimeBasis.COMBINED,
                if (spec.key == "heart_rate" && (chartSeries == null || (snapshot.fitHeartRateCount ?: 0) == 0)) fitEmptyNote(snapshot) else null,
                if (spec.key == "heart_rate" && snapshot.fitKinds.isNotEmpty()) FitKindText.note(Strings.of(context), snapshot.fitKinds, snapshot.fitDuplicates, snapshot.liveHeartRateCount ?: 0)
                else if (spec.key == "stress") stressRangeNote(points)
                else if (spec.key == "resting_heart_rate") if (snapshot.restingLiveDays > 0)
                    context.getString(R.string.ht_resting_daily_live_note, snapshot.restingLiveDays) else context.getString(R.string.ht_resting_daily_note) else null,
                toggle)
        } else collapsedCard(spec, count, toggle)
        return current
    }

    /** #1016: share of the shown stress values per vendor range; null without values. */
    private fun stressRangeNote(points: List<HistoryPoint>): String? = StressRanges.text(points.map { it.value }, { r ->
        context.getString(when (r) { StressRanges.Range.REST -> R.string.stress_range_rest; StressRanges.Range.LOW -> R.string.stress_range_low
            StressRanges.Range.MEDIUM -> R.string.stress_range_medium; StressRanges.Range.HIGH -> R.string.stress_range_high })
    }) { context.getString(R.string.stress_range_note, it) }

    private fun accentFor(spec: HistoryMetricCatalog.Spec): Int = when (spec.key) {
        "heart_rate", "resting_heart_rate" -> palette.pulse
        "spo2", "respiration" -> palette.oxygen
        else -> palette.accent
    }

    private fun collapsedCard(spec: HistoryMetricCatalog.Spec, count: Int, toggle: () -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            FoldTiles.style(context, this, FoldTiles.Level.GROUP)
            tag = "history_series_${spec.title}"
            addView(foldButton(spec.title, false, toggle), LayoutParams(dp(48), dp(48)))
            addView(PlIcon.view(context, DashboardMetricIconView.iconFor(spec.title), 20, accentFor(spec)),
                LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(7) })
            addView(label(DomainText.tr(context, spec.title), DesignTokens.GROUP_TITLE_SP, palette.ink, true).apply {
                DesignTokens.heading(this, DesignTokens.GROUP_TITLE_SP, palette.ink)
            }, LayoutParams(0, -2, 1f))
            addView(label(context.getString(R.string.hv_fold_count, count), 12f, palette.muted), LayoutParams(-2, -2))
        }

    private fun foldButton(title: String, expanded: Boolean, toggle: () -> Unit): TextView =
        label(FoldTiles.marker(expanded), DesignTokens.GROUP_TITLE_SP, palette.ink, true).apply {
            gravity = Gravity.CENTER
            minWidth = dp(48); minHeight = dp(48)
            isClickable = true; isFocusable = true
            tag = "history_fold_$title"
            contentDescription = context.getString(if (expanded) R.string.hv_fold_collapse_cd else R.string.hv_fold_expand_cd,
                DomainText.tr(context, title))
            setOnClickListener { toggle() }
        }

    private fun showFailure() {
        hideLoadingOverlay()
        removeAllViews()
        addView(label(context.getString(R.string.hv_failed), 14f, palette.muted),
            LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        addView(label(context.getString(R.string.hv_retry), 14f, palette.accent, true).apply {
            tag = "history_retry"
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            setOnClickListener { refresh() }
        }, LayoutParams(-1, -2))
    }

    private fun showMetricInfo(title: String, unit: String, basis: TimeBasis = TimeBasis.PHONE_RECEIVED) {
        val profile = MetricReferenceProfile.forMetric(DashboardMetric(title, "Keine Messdaten", ""))
        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(8))
        }
        fun row(symbol: String, text: String, url: String? = null) {
            val icon = MetricInfoIconMapping.forSymbol(symbol)
            val line = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            line.addView(PlIcon.view(context, icon, 18, if (url == null) palette.muted else palette.accent),
                LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
            line.addView(TextView(context).apply {
                this.text = text
                textSize = 14f
                setTextColor(if (url == null) palette.ink else palette.accent)
                if (url != null) {
                    isFocusable = true
                    isClickable = true
                    setOnClickListener {
                        try { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(url))) } catch (_: Exception) { }
                    }
                }
            }, LayoutParams(0, -2, 1f))
            content.addView(line)
        }
        row("▬", context.getString(R.string.ov_scale, (profile?.minimum ?: 0).toString(), (profile?.maximum ?: if (unit == "%") 100 else 240).toString(), unit))
        profile?.referenceMinimum?.let { low ->
            row("▰", "$low–${profile.referenceMaximum} $unit · ${DomainText.tr(context, profile.referenceLabel ?: "")}")
        }
        profile?.sourceName?.let { row("↗", context.getString(R.string.ov_source, it), profile.sourceUrl) }
        row("⚠", profile?.caveat?.let { DomainText.tr(context, it) } ?: context.getString(R.string.hv_no_norm))
        row("◷", DomainText.tr(context, basis.info))
        androidx.appcompat.app.AlertDialog.Builder(context)
            .setTitle("ⓘ  ${DomainText.tr(context, title)}")
            .setView(content)
            .setPositiveButton(context.getString(R.string.action_close), null)
            .show()
    }

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
        includeFontPadding = false
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
}

private class HistoryScatterChartView(
    context: Context,
    private val buckets: List<HistoryBucket>,
    private val storedPointCount: Int,
    private val start: java.time.Instant,
    private val end: java.time.Instant,
    private val axis: AxisScale,
    private val accent: Int,
    range: HistoryRange,
    private val resolution: HistoryResolution
) : View(context) {
    private val palette = AppPalette.of(context)
    private val frame = ChartFrame(context)
    private val density = resources.displayMetrics.density
    private val gapStyle = ChartGaps.Style(palette.muted, density)
    private val noDataText: String = context.getString(R.string.tl_no_data)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val plot = RectF()
    private var selectedTime: java.time.Instant? = null
    private val timeFormatter = DateTimeFormatter.ofPattern(if (range == HistoryRange.DAY) "HH:mm" else "dd.MM")
        .withZone(ZoneId.systemDefault())

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = context.getString(R.string.hv_chart_cd, storedPointCount, buckets.size, DomainText.tr(context, resolution.label),
            axis.minimum, axis.maximum, HistoryAxisSpeech.span(Strings.of(context), start, end, range, ZoneId.systemDefault(), context.shortDatePattern(true), context.shortDatePattern(false)))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val left = frame.left
        val right = w - frame.rightMargin
        val top = frame.topMargin
        val bottom = h - frame.bottomMargin
        if (right <= left || bottom <= top) return
        plot.set(left, top, right, bottom)
        frame.horizontal(canvas, plot, ChartFrame.ticks(axis.minimum.toDouble(), axis.maximum.toDouble(), 1.0),
            { value -> plot.bottom - ((value - axis.minimum) / axis.span * plot.height()).toFloat() }, frame::number)
        val zone = ZoneId.systemDefault()
        val span = java.time.Duration.between(start, end).toMillis().coerceAtLeast(1L)
        val bucketMillis = resolution.duration.toMillis()
        val tickCount = ((span + bucketMillis - 1L) / bucketMillis).toInt().coerceAtLeast(1)
        val labels = mutableListOf<Pair<Float, String>>()
        paint.style = Paint.Style.STROKE
        for (index in 0..tickCount) {
            val fraction = index.toFloat() / tickCount
            val x = plot.left + fraction * plot.width()
            val major = index % resolution.majorTickEvery == 0 || index == tickCount
            if (index > 0) {
                paint.color = palette.track
                paint.alpha = if (major) 150 else 65
                paint.strokeWidth = if (major) 1f * density else 0.7f * density
                canvas.drawLine(x, plot.top, x, plot.bottom, paint)
            }
            paint.alpha = 255
            paint.strokeWidth = 1f * density
            canvas.drawLine(x, plot.bottom, x, plot.bottom + (if (major) 4f else 2.5f) * density, paint)
            if (major) {
                val time = start.plusMillis(span * index / tickCount).atZone(zone)
                labels += x to timeFormatter.format(time)
            }
        }
        frame.xAxis(canvas, plot, labels)

        // owner 29.11.: time slots without any value up to now as hatched "no data" boxes (ChartGaps), like every chart
        run {
            val nowMs = System.currentTimeMillis()
            val starts = buckets.map { it.start.toEpochMilli() }.sorted()
            var runStart = -1
            fun flush(endIndex: Int) {
                if (runStart >= 0) {
                    ChartGaps.draw(canvas, plot.left + runStart.toFloat() / tickCount * plot.width(), plot.top,
                        plot.left + endIndex.toFloat() / tickCount * plot.width(), plot.bottom, gapStyle, noDataText)
                    runStart = -1
                }
            }
            for (i in 0 until tickCount) {
                val slot = start.toEpochMilli() + i * bucketMillis
                if (slot >= nowMs) { flush(i); break }
                val has = starts.any { it >= slot && it < slot + bucketMillis }
                if (!has) { if (runStart < 0) runStart = i } else flush(i)
                if (i == tickCount - 1) flush(tickCount)
            }
        }
        // #812 4: thin line through the bucket means (sum/count of the single values) of directly adjacent buckets;
        // an empty bucket ends it – no bridge over gaps
        run {
            val line = android.graphics.Path(); var prevEnd: java.time.Instant? = null
            buckets.sortedBy { it.start }.forEach { b ->
                val c = b.start.plusMillis(java.time.Duration.between(b.start, b.end).toMillis() / 2L)
                val px = plot.left + (java.time.Duration.between(start, c).toMillis().toDouble() / span).toFloat().coerceIn(0f, 1f) * plot.width()
                val py = plot.bottom - ((b.mean.toFloat() - axis.minimum) / axis.span).coerceIn(0f, 1f) * plot.height()
                if (prevEnd == b.start) line.lineTo(px, py) else line.moveTo(px, py)
                prevEnd = b.end
            }
            paint.color = palette.ink; paint.alpha = 200; paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.6f * density
            paint.strokeJoin = Paint.Join.ROUND; paint.strokeCap = Paint.Cap.ROUND
            canvas.drawPath(line, paint); paint.alpha = 255
        }
        buckets.forEach { bucket ->
            val center = bucket.start.plusMillis(java.time.Duration.between(bucket.start, bucket.end).toMillis() / 2L)
            val xFraction = (java.time.Duration.between(start, center).toMillis().toDouble() / span)
                .toFloat().coerceIn(0f, 1f)
            val x = plot.left + xFraction * plot.width()
            val minY = plot.bottom - ((bucket.minimum.toFloat() - axis.minimum) / axis.span).coerceIn(0f, 1f) * plot.height()
            val medianY = plot.bottom - ((bucket.median.toFloat() - axis.minimum) / axis.span).coerceIn(0f, 1f) * plot.height()
            val maxY = plot.bottom - ((bucket.maximum.toFloat() - axis.minimum) / axis.span).coerceIn(0f, 1f) * plot.height()
            paint.color = accent
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.1f * density
            canvas.drawLine(x, maxY, x, minY, paint)
            canvas.drawLine(x - 1.5f * density, maxY, x + 1.5f * density, maxY, paint)
            canvas.drawLine(x - 1.5f * density, minY, x + 1.5f * density, minY, paint)
            paint.style = Paint.Style.FILL
            canvas.drawCircle(x, medianY, ChartPointStyle.historyMedianRadius(density), paint)
            // arithmetic mean as a small ring: where it differs from the median the distribution is skewed (#79)
            if (bucket.count > 1) {
                val meanY = plot.bottom - ((bucket.mean.toFloat() - axis.minimum) / axis.span).coerceIn(0f, 1f) * plot.height()
                paint.style = Paint.Style.STROKE; paint.strokeWidth = 1f * density
                canvas.drawCircle(x, meanY, ChartPointStyle.historyMeanRadius(density), paint)
                paint.style = Paint.Style.FILL
            }
        }
        selectedTime?.let { time ->
            val selected = buckets.firstOrNull { time >= it.start && time < it.end }
            if (selected == null) {
                val x = plot.left + (historyTimeFraction(time, start, end) ?: 0f) * plot.width()
                frame.crosshair(canvas, plot, x)
                frame.markerLabel(canvas, plot, x, "${timeFormatter.format(time)} · $noDataText")
            } else {
                val center = selected.start.plusMillis(java.time.Duration.between(selected.start, selected.end).toMillis() / 2)
                val x = plot.left + (historyTimeFraction(center, start, end) ?: 0f) * plot.width()
                val y = plot.bottom - ((selected.mean - axis.minimum) / axis.span).coerceIn(0.0, 1.0).toFloat() * plot.height()
                frame.marker(canvas, plot, x, y, "${timeFormatter.format(center)} · ${formatMean(selected.mean)}", accent)
            }
        }
    }

    private fun formatMean(value: Double): String = java.text.NumberFormat.getNumberInstance(context.displayLocale()).apply {
        maximumFractionDigits = 1
    }.format(value)

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE -> {
                if (plot.width() <= 0) return false
                val span = java.time.Duration.between(start, end).toMillis().coerceAtLeast(1L)
                val offset = (ChartFrame.fractionAt(event.x, plot.left, plot.right) * span).toLong().coerceIn(0L, span - 1)
                val time = start.plusMillis(offset)
                selectedTime = time
                val bucket = buckets.firstOrNull { time >= it.start && time < it.end }
                contentDescription = "${timeFormatter.format(time)} · ${bucket?.let { formatMean(it.mean) } ?: noDataText}"
                invalidate()
                return true
            }
            android.view.MotionEvent.ACTION_UP -> { performClick(); return true }
            android.view.MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()
}

/** Titles of device-scale series whose axis is never fitted to the data (#1032). */
internal val FULL_SCALE_TITLES = setOf("Stress", "Body Battery")

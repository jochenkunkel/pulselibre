package de.pulselibre

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import java.text.NumberFormat
import java.util.Locale
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/** Shared sleep-card projections, invalidated with the underlying SleepStages cache. */
internal object SleepCardCache {
    data class Snapshot(
        val version: Long,
        val nights: Pair<List<SleepStages.Night>, Long>?,
        val assessments: List<BandSleepAssessment.Night>,
        val nightStats: Map<Long, NightStatsCore.Stats>
    )

    private val lock = Any()
    @Volatile private var state = Snapshot(0L, null, emptyList(), emptyMap())

    fun snapshot(): Snapshot = state

    /** Returns null if an invalidation happened while the background refresh was reading SQLite. */
    fun publish(
        expectedVersion: Long,
        nights: Pair<List<SleepStages.Night>, Long>,
        assessments: List<BandSleepAssessment.Night>,
        nightStats: Map<Long, NightStatsCore.Stats>
    ): Boolean? = synchronized(lock) {
        if (state.version != expectedVersion) return@synchronized null
        val changed = nights.first != state.nights?.first || assessments != state.assessments || nightStats != state.nightStats
        state = state.copy(nights = nights, assessments = assessments, nightStats = nightStats)
        changed
    }

    fun invalidate() {
        synchronized(lock) {
            state = Snapshot(state.version + 1, null, emptyList(), emptyMap())
        }
    }
}

/** Read-only cards for locally received observations. No transport or persistence ownership. */
class DashboardOverviewView(context: Context) : LinearLayout(context) {
    internal constructor(context: Context, sleepStageReadPort: SleepStageReadPort) : this(context) {
        this.sleepStageReadPort = sleepStageReadPort
    }

    private val palette = AppPalette.of(context)
    private val ink = palette.ink
    private val muted = palette.muted
    private val violet = palette.accent
    internal var openDay: ((String) -> Unit)? = null
    private var lastPulse: HeartRateGaugeModel? = null
    private var stepGoal: Int? = null
    private var sleepStageReadPort: SleepStageReadPort = DatabaseSleepStageReadPort(context.applicationContext)

    init {
        orientation = VERTICAL
        // Drop a legacy manual mode left by older app versions; mode is now step-derived.
        context.getSharedPreferences("dashboard_display", Context.MODE_PRIVATE).edit()
            .remove("pulse_context").apply()
    }

    private var lastMetrics: List<DashboardMetric> = emptyList()
    private var lastActivity: StepActivityEstimate = StepActivityEstimate.UNKNOWN
    private val displayPrefs get() = context.getSharedPreferences("dashboard_display", Context.MODE_PRIVATE)

    private data class CachedTile(val dataKey: String, val view: View, val refreshHooks: List<() -> Unit>)

    /** UI-owned reuse cache: unchanged tiles keep their view and async state across 5s dashboard refreshes. */
    private val tileCache = LinkedHashMap<String, CachedTile>()
    private val usedTileKeys = HashSet<String>()
    private var buildingTileHooks: MutableList<() -> Unit>? = null
    private val insightRenderers = ConcurrentHashMap<String, (TileInsight) -> Unit>()
    private val insightLoading = ConcurrentHashMap.newKeySet<String>()
    private val insightRequestIds = ConcurrentHashMap<String, Long>()
    @Volatile private var stepLoading = false
    private var stepLoadToken = 0L
    @Volatile private var nightLoading = false
    @Volatile private var hrvLoading = false
    @Volatile private var sleepLoading = false
    private var sleepLoadToken = 0L
    private var sleepFill: ((List<SleepStages.Night>) -> Unit)? = null

    fun render(allMetrics: List<DashboardMetric>, activity: StepActivityEstimate = StepActivityEstimate.UNKNOWN) {
        lastMetrics = allMetrics; lastActivity = activity
        usedTileKeys.clear()
        val metrics = applyLocalStepGoal(allMetrics,
            context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).getString("step_goal", null),
            StepGoalSettings.dynamicCap(context))
        stepGoal = metrics.firstOrNull { it.title == "Schrittziel" }?.value?.toIntOrNull()
        val overview = dashboardOverview(metrics)
        val keys = DashboardLayout.defaultKeys(overview.details.map { it.title })
        val entries = DashboardLayout.resolve(DashboardLayout.decode(displayPrefs.getString(LAYOUT_KEY, null)), keys)
        val now = Instant.now()
        detachCachedTiles()
        removeAllViews()
        addBandActivityBanner()
        if (DashboardLayout.isDefault(entries, keys)) renderDefault(overview, activity, now) else renderCustom(overview, activity, entries, now)
        addCustomizeButton(entries)
        pruneUnusedTiles()
    }

    /** Detach cached tile views before their old row parents are discarded, so they can be reattached safely. */
    private fun detachCachedTiles() {
        tileCache.values.forEach { tile -> (tile.view.parent as? ViewGroup)?.removeView(tile.view) }
    }

    private fun pruneUnusedTiles() {
        val iterator = tileCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in usedTileKeys) {
                (entry.value.view.parent as? ViewGroup)?.removeView(entry.value.view)
                iterator.remove()
            }
        }
    }

    private fun <T : View> obtainTile(key: String, dataKey: String, create: () -> T): T {
        usedTileKeys += key
        val existing = tileCache[key]
        if (existing != null && existing.dataKey == dataKey) {
            (existing.view.parent as? ViewGroup)?.removeView(existing.view)
            existing.refreshHooks.forEach { hook ->
                try {
                    hook()
                } catch (_: Exception) {
                    // A tile refresh hook must never break the whole dashboard render.
                }
            }
            @Suppress("UNCHECKED_CAST")
            return existing.view as T
        }
        if (existing != null) {
            (existing.view.parent as? ViewGroup)?.removeView(existing.view)
            tileCache.remove(key)
        }
        val hooks = ArrayList<() -> Unit>()
        val previous = buildingTileHooks
        buildingTileHooks = hooks
        val view = try {
            create()
        } finally {
            buildingTileHooks = previous
        }
        tileCache[key] = CachedTile(dataKey, view, hooks)
        return view
    }

    private fun registerTileRefresh(hook: () -> Unit) {
        buildingTileHooks?.add(hook)
    }

    private fun metricDataKey(metric: DashboardMetric, accent: Int, now: Instant, stepGoalSensitive: Boolean = false): String = buildString {
        append(metric.title).append('|').append(metric.value).append('|').append(metric.note).append('|')
        append(metric.receivedAt?.toEpochMilli()).append('|').append(ReceptionFreshness.of(metric.receivedAt, now).name)
        append('|').append(accent).append('|').append(palette.dark)
        if (stepGoalSensitive) append('|').append(stepGoal)
        if (metric.title == "Sauerstoffsättigung · SpO₂") append('|').append(SpO2DisplaySettings.read(context))
    }

    private fun metricTile(metric: DashboardMetric, accent: Int, now: Instant): MetricCard {
        val key = "metric:${metric.title}"
        val dataKey = metricDataKey(metric, accent, now, stepGoalSensitive = metric.title == "Schritte (Tageszähler)")
        return obtainTile(key, dataKey) { metricCard(metric, accent) }
    }

    private fun pulseTile(metric: DashboardMetric, activity: StepActivityEstimate, now: Instant): MetricCard {
        val dataKey = metricDataKey(metric, palette.pulse, now) + "|activity=" + activity.toString()
        return obtainTile("metric:${metric.title}", dataKey) { pulseCard(metric, activity) }
    }

    private fun stepTile(steps: DashboardMetric, goal: DashboardMetric, now: Instant): View {
        val dataKey = buildString {
            append(steps.title).append('|').append(steps.value).append('|').append(steps.note).append('|')
            append(steps.receivedAt?.toEpochMilli()).append('|').append(ReceptionFreshness.of(steps.receivedAt, now).name)
            append('|').append(goal.value).append('|').append(goal.note).append('|').append(stepGoal)
        }
        return obtainTile("special:steps", dataKey) { stepCard(steps, goal) }
    }

    private fun sleepTile(metric: DashboardMetric, now: Instant): MetricCard {
        val dataKey = metricDataKey(metric, violet, now)
        return obtainTile("metric:${metric.title}", dataKey) { sleepCard(metric) }
    }

    private fun nightTile(): View = obtainTile("special:night", "night|${palette.dark}") { nightOxygenCard() }

    private fun hrvTile(): View = obtainTile("special:hrv", "hrv|${palette.dark}") { hrvCard() }

    /** #737: while the band reports an unfinished activity it holds its files back; say so above the tiles. */
    private fun addBandActivityBanner() {
        if (!BandActivityStore.isActiveNow(context)) return
        addView(label(context.getString(R.string.ov_band_activity_running), 13f, ink, true).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            tag = "band_activity_banner"
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(12).toFloat(); setColor(palette.card)
            }
        }, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }

    private fun renderDefault(overview: DashboardOverview, activity: StepActivityEstimate, now: Instant) {
        addCardPair(overview.vitalSigns) { metric ->
            if (metric.title == "Herzfrequenz") pulseTile(metric, activity, now)
            else metricTile(metric, palette.oxygen, now)
        }
        addView(sleepTile(overview.sleep, now),
            LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        addView(nightTile())
        addView(hrvTile())
        // #812: no "Heute auf einen Blick" / "Tagesstand" / "Weitere Gesundheitswerte" headings (the tiles say it)
        addView(stepTile(overview.steps, overview.stepGoal, now),
            LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        overview.details.chunked(2).forEach { pair ->
            addCardPair(pair) { metric -> metricTile(metric, ink, now) }
        }
    }

    /** User layout (#267): favourites first under "Im Fokus", hidden tiles omitted, half-width tiles pair up. */
    private fun renderCustom(overview: DashboardOverview, activity: StepActivityEstimate, entries: List<DashboardLayout.Entry>, now: Instant) {
        val byKey = (overview.vitalSigns + overview.details).associateBy { it.title }
        val order = DashboardLayout.displayOrder(entries)
        if (order.isEmpty()) {
            addView(label(context.getString(R.string.ov_all_hidden), 13f, muted).apply {
                tag = "dashboard_all_hidden"
            }, LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(8) })
            return
        }
        fun renderRows(part: List<DashboardLayout.Entry>) {
            DashboardLayout.rows(part).forEach { row ->
                val key = row.first()
                when {
                    key == DashboardLayout.SLEEP -> addView(sleepTile(overview.sleep, now), LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    key == DashboardLayout.NIGHT -> addView(nightTile())
                    key == DashboardLayout.HRV -> addView(hrvTile())
                    key == DashboardLayout.STEPS -> addView(stepTile(overview.steps, overview.stepGoal, now), LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    else -> addCardPair(row.mapNotNull { byKey[it] }) { metric ->
                        when (metric.title) {
                            DashboardLayout.HEART -> pulseTile(metric, activity, now)
                            DashboardLayout.SPO2 -> metricTile(metric, palette.oxygen, now)
                            else -> metricTile(metric, ink, now)
                        }
                    }
                }
            }
        }
        val favorites = order.filter { it.favorite }
        if (favorites.isNotEmpty()) {
            heading(context.getString(R.string.ov_in_focus))
            renderRows(favorites)
            val rest = order.filterNot { it.favorite }
            if (rest.isNotEmpty()) { heading(context.getString(R.string.ov_more_tiles)); renderRows(rest) }
        } else renderRows(order)
    }

    private fun addCustomizeButton(entries: List<DashboardLayout.Entry>) {
        addView(label(context.getString(R.string.ov_customize), 13f, palette.accent, true).apply {
            tag = "dashboard_customize"
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            isClickable = true; isFocusable = true
            contentDescription = context.getString(R.string.ov_customize_cd)
            setOnClickListener {
                showDashboardCustomize(context, entries,
                    onSave = { saved ->
                        displayPrefs.edit().putString(LAYOUT_KEY, DashboardLayout.encode(saved)).apply()
                        render(lastMetrics, lastActivity)
                    },
                    onReset = {
                        displayPrefs.edit().remove(LAYOUT_KEY).apply()
                        render(lastMetrics, lastActivity)
                    })
            }
        }, LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(8) })
    }

    private fun stepCard(steps: DashboardMetric, goal: DashboardMetric): View {
        val integers = NumberFormat.getIntegerInstance(context.displayLocale())
        val count = steps.value.toLongOrNull()?.takeIf { it >= 0 }
        val target = goal.value.toLongOrNull()?.takeIf { it > 0 }
        val progress = stepGoalProgress(steps, goal)
        val metric = steps.copy(title = "Schritte heute",
            value = count?.let { context.getString(R.string.ov_steps_count, integers.format(it)) } ?: MetricText.NO_DATA)
        return card(metric).apply {
            // Background layer: faint 15-minute bars behind all texts, clipped to the rounded tile (#122).
            val bars = StepBarsView(context, palette.accent)
            addView(bars, 0, android.widget.FrameLayout.LayoutParams(-1, -1))
            clipToOutline = true
            val trendNote = label("", 11f, muted).apply { tag = "dashboard_step_trend_note"; visibility = View.GONE }
            var baseDescription = ""   // the tile's own description without the trend sentence; set once the tile is built
            fun showSteps(series: StepIntervals.Series?) {
                bars.show(series)
                if (series == null) return
                if (series.observed > 0) {
                    contentDescription = context.getString(R.string.ov_steps_trend_partial_cd, baseDescription, series.observed, series.values.size)
                    trendNote.visibility = View.GONE
                } else {
                    contentDescription = context.getString(R.string.ov_steps_trend_none_cd, baseDescription)
                    trendNote.text = context.getString(R.string.ov_steps_trend_none)
                    trendNote.visibility = View.VISIBLE
                }
            }
            var seriesAppliedOnce = false
            var appliedSeries: StepIntervals.Series? = null
            stepBarsTarget = { series ->
                seriesAppliedOnce = true
                appliedSeries = series
                showSteps(series)
            }
            cachedStepSeries?.let { stepBarsTarget?.invoke(it) }
            if (cachedStepSeries == null || System.currentTimeMillis() - cachedStepAt > STEP_CACHE_MS) loadStepSeries()
            registerTileRefresh {
                val cached = cachedStepSeries
                if (cached != null && (!seriesAppliedOnce || cached !== appliedSeries)) {
                    stepBarsTarget?.invoke(cached)
                }
                if (cached == null || System.currentTimeMillis() - cachedStepAt > STEP_CACHE_MS) loadStepSeries()
            }
            // Layout after design/step-tile-background-bars-mockup.svg: title row with a mint percent pill,
            // big number with a smaller unit, thin goal bar, goal line.
            val titleRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            titleRow.addView(header(metric), LayoutParams(0, -2, 1f))
            val percentText = progress?.let {
                "≈ " + NumberFormat.getNumberInstance(context.displayLocale()).apply { maximumFractionDigits = 0 }.format(it) + " %"
            }
            if (percentText != null) titleRow.addView(label(percentText, 13f, if (palette.dark) 0xFF0E3B33.toInt() else 0xFF0E5A49.toInt(), true).apply {
                tag = "dashboard_step_percent"
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = GradientDrawable().apply { setColor(DesignTokens.MINT); cornerRadius = dp(16).toFloat() }
                contentDescription = null
            }, LayoutParams(-2, -2).apply { marginEnd = dp(34) })
            content.addView(titleRow)
            val big = android.text.SpannableString(count?.let { context.getString(R.string.ov_steps_count, integers.format(it)) } ?: context.getString(R.string.metric_no_data))
            if (count != null) {
                val split = integers.format(count).length
                big.setSpan(android.text.style.AbsoluteSizeSpan(38, true), 0, split, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                big.setSpan(android.text.style.AbsoluteSizeSpan(16, true), split, big.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                big.setSpan(android.text.style.ForegroundColorSpan(muted), split, big.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            content.addView(label("", 22f, ink, true).apply { text = big; tag = "dashboard_step_value" },
                LayoutParams(-1, -2).apply { topMargin = dp(10) })
            val targetSource = context.getString(if (goal.note == LOCAL_STEP_GOAL_NOTE) R.string.ov_step_goal_own else R.string.ov_step_goal_device)
            val reached = stepGoalStatus(steps, goal)?.let { DomainText.tr(context, it) }
            val targetText = target?.let { context.getString(R.string.ov_step_target, targetSource, integers.format(it)) + (reached?.let { r -> " · $r" } ?: "") }
                ?: context.getString(R.string.ov_step_target_none)
            contentDescription = "${MetricText.title(context, metric.title)}. ${MetricText.value(context, metric.value)}. $targetText."
            baseDescription = contentDescription.toString()
            if (progress != null) {
                val percentValue = progress
                val percent = NumberFormat.getNumberInstance(context.displayLocale()).apply {
                    maximumFractionDigits = 1
                }.format(progress)
                contentDescription = context.getString(R.string.ov_step_percent_cd, contentDescription, percent)
                baseDescription = contentDescription.toString()
                content.addView(android.widget.ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                    tag = "dashboard_step_progress"
                    max = 1000
                    this.progress = (percentValue.coerceIn(0.0, 100.0) * 10).toInt()
                    progressTintList = android.content.res.ColorStateList.valueOf(palette.indicator)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LayoutParams(-1, dp(10)).apply { topMargin = dp(10) })
            }
            content.addView(label(targetText, 13f, muted), LayoutParams(-1, -2).apply { topMargin = dp(6) })
            content.addView(trendNote, LayoutParams(-1, -2).apply { topMargin = dp(4) })
            if (cachedStepSeries != null) showSteps(cachedStepSeries)
        }
    }

    private var stepBarsTarget: ((StepIntervals.Series?) -> Unit)? = null

    /** Reads today's step counter observations once (cached) and fills whichever step tile is on screen. */
    private fun loadStepSeries() {
        if (stepLoading) return
        stepLoading = true
        val token = ++stepLoadToken
        val app = context.applicationContext
        Thread {
            val series = try {
                val zone = java.time.ZoneId.systemDefault()
                val now = java.time.Instant.now()
                val day = DashboardDay(java.time.LocalDate.now(zone), zone)
                val read = DashboardDayReader(app).read(DashboardMeasurement.STEPS, day, now)
                StepIntervals.compute(read.points, day)
            } catch (_: Exception) { null }
            if (token == stepLoadToken) {
                cachedStepSeries = series
                cachedStepAt = System.currentTimeMillis()
                stepLoading = false
                post { if (isAttachedToWindow && token == stepLoadToken) stepBarsTarget?.invoke(series) }
            }
        }.start()
    }

    private fun pulseCard(metric: DashboardMetric, activity: StepActivityEstimate): MetricCard {
        val model = HeartRateGaugeModel.from(metric)
        val previous = lastPulse
        lastPulse = model
        val card = card(metric)
        card.content.addView(header(metric))
        val gauge = HeartRateGaugeView(context)
        gauge.show(model, activity)
        card.content.addView(gauge, LayoutParams(-1, -2))
        card.content.addView(label(DomainText.activityCaption(context, activity), 11f, muted),
            LayoutParams(-1, -2).apply { topMargin = dp(2) })
        // #785: counters still arrive but no pulse -> the band is probably not on the wrist
        val rec = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        WearInference.secondsWithoutPulse(RecorderStatus.isRunning(rec), metric.receivedAt?.toEpochMilli(),
            rec.getLong(CirqaContinuousRecordingService.KEY_LAST_READING_MS, 0L).takeIf { it > 0 }, System.currentTimeMillis())?.let { _ ->
            // owner 29.11.: the time since removal is unknowable; the clock time of the last pulse is exact
            val last = java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(java.time.ZoneId.systemDefault()).format(metric.receivedAt)
            card.content.addView(label(context.getString(R.string.wear_no_pulse_hint, last), 12f, palette.pulse).apply { tag = "pulse_not_worn" },
                LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }
        attachInsights(card, metric.copy(title = DashboardMeasurement.PULSE.title), card.content.let { palette.pulse })
        if (previous?.bpm != null && model.bpm != null && previous.bpm != model.bpm) {
            gauge.post { if (gauge.isAttachedToWindow) gauge.show(model, activity, previous.fraction) }
        }
        return card
    }

    private fun nightOxygenCard(): View {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP))
            background = GradientDrawable().apply {
                setColor(palette.card)
                cornerRadius = dp(DesignTokens.SUB_CORNER_DP).toFloat()
                UnvalidatedFeatures.mark(this, resources.displayMetrics.density, palette.dark)
            }
            tag = "dashboard_night_oxygen_insights"
            contentDescription = context.getString(R.string.ov_night_cd)
        }
        val titleRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(PlIcon.view(context, PlIcon.INFO_TIME, DesignTokens.TITLE_ICON_DP, palette.accent),
                LayoutParams(dp(DesignTokens.TITLE_ICON_DP), dp(DesignTokens.TITLE_ICON_DP)).apply { marginEnd = dp(DesignTokens.TITLE_ICON_GAP_DP) })
            addView(label(context.getString(R.string.ov_night_title), DesignTokens.SUB_TITLE_SP, ink, true).apply {
                tag = "dashboard_night_title"; DesignTokens.heading(this, DesignTokens.SUB_TITLE_SP, ink)
            }, LayoutParams(0, -2, 1f))
            addView(android.widget.ImageView(context).apply {
                setImageDrawable(PlIcon.drawable(context, PlIcon.HOURGLASS, 22, palette.muted))
                contentDescription = context.getString(R.string.ov_night_loading_cd)
                tag = "night_status_icon"
            }, LayoutParams(dp(22), dp(22)))
        }
        card.addView(titleRow)
        val insightRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nightReason = label("", 10f, muted)
        fun fill(night: NocturnalOxygen.Summary?) {
            insightRow.removeAllViews()
            if (night == null) {
                addNightIndicator(insightRow, PlIcon.OXYGEN, "SpO₂", context.getString(R.string.ov_night_loading), palette.muted)
                return
            }
            val nf = java.text.NumberFormat.getNumberInstance(context.displayLocale()).apply { maximumFractionDigits = 1 }
            val notComputable = context.getString(R.string.ov_not_computable)
            addNightIndicator(insightRow, PlIcon.RECOVERY, context.getString(R.string.ov_night_hours),
                java.text.NumberFormat.getIntegerInstance(context.displayLocale()).format(night.samples), palette.muted,
                description = context.getString(R.string.ov_night_samples_cd, night.samples.toString()))
            addNightIndicator(insightRow, PlIcon.HOURGLASS, context.getString(R.string.ov_night_coverage),
                night.coveragePercent?.let { "${nf.format(it)} %" } ?: notComputable, palette.muted)
            addNightIndicator(insightRow, PlIcon.SIGNAL, "T90",
                if (!night.computable) notComputable else context.getString(R.string.ov_night_minutes, nf.format(night.minutesBelow90)), palette.muted)
            addNightIndicator(insightRow, PlIcon.BREATHING, "ODI3 / ODI4",
                if (!night.computable) notComputable
                else night.odi3?.let { context.getString(R.string.ov_night_odi_value, nf.format(it), nf.format(night.odi4)) } ?: notComputable, palette.muted)
            // The hourglass only belongs to the loading state.
            findViewWithTag<View>("night_status_icon")?.apply { visibility = View.GONE; contentDescription = null }
            if (night.reason != "ok") nightReason.text = DomainText.nightReason(context, night.reason)
        }
        // The overview re-renders whenever readings arrive; show the cached result at once and let the
        // single background load update whichever card is currently on screen.
        var appliedOnce = false
        var appliedNight: NocturnalOxygen.Summary? = null
        fun apply(summary: NocturnalOxygen.Summary?) {
            if (appliedOnce && summary === appliedNight) return
            appliedOnce = true
            appliedNight = summary
            fill(summary)
        }
        fun applyAndMaybeLoad() {
            apply(cachedNight)
            if (cachedNight == null || System.currentTimeMillis() - cachedNightAt > NIGHT_CACHE_MS) loadNight()
        }
        nightFill = ::apply
        card.addView(insightRow, LayoutParams(-1, -2).apply { topMargin = dp(DesignTokens.SUB_GAP_DP) })
        card.addView(nightReason, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        card.addView(label(context.getString(R.string.ov_night_footer), 10f, muted).apply {
            gravity = Gravity.END
            contentDescription = context.getString(R.string.ov_night_footer_cd)
        }, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        card.isFocusable = true
        card.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        registerTileRefresh { applyAndMaybeLoad() }
        applyAndMaybeLoad()
        return card
    }

    /**
     * #875/#1050: the band's HRV summary (FIT 370, Garmin FIT SDK profile 21.223.0) as written by the band: last
     * night's average, 7-day average, status code name and the balanced baseline range. Band-only and not validated
     * (violet frame like the night tile); nothing is computed. Hidden content is replaced by an honest empty note.
     */
    private fun hrvCard(): View {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP))
            background = GradientDrawable().apply {
                setColor(palette.card)
                cornerRadius = dp(DesignTokens.SUB_CORNER_DP).toFloat()
                UnvalidatedFeatures.mark(this, resources.displayMetrics.density, palette.dark)
            }
            tag = "dashboard_hrv"
        }
        card.addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(PlIcon.view(context, PlIcon.RR_INTERVAL, DesignTokens.TITLE_ICON_DP, palette.accent),
                LayoutParams(dp(DesignTokens.TITLE_ICON_DP), dp(DesignTokens.TITLE_ICON_DP)).apply { marginEnd = dp(DesignTokens.TITLE_ICON_GAP_DP) })
            addView(label(context.getString(R.string.ov_hrv_title), DesignTokens.SUB_TITLE_SP, ink, true).apply {
                DesignTokens.heading(this, DesignTokens.SUB_TITLE_SP, ink)
            }, LayoutParams(0, -2, 1f))
        })
        val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val note = label("", 10f, muted).apply { tag = "dashboard_hrv_note" }
        fun fill(s: HrvBandSummary.Summary?) {
            row.removeAllViews()
            if (s == null) {
                note.text = context.getString(if (hrvLoaded) R.string.ov_hrv_none else R.string.ov_night_loading)
                card.contentDescription = context.getString(R.string.ov_hrv_title) + ": " + note.text
                return
            }
            val nf = java.text.NumberFormat.getIntegerInstance(context.displayLocale())
            val dash = context.getString(R.string.ov_not_computable)
            fun ms(v: Double?) = v?.let { context.getString(R.string.ov_hrv_ms, nf.format(Math.round(it))) } ?: dash
            addNightIndicator(row, PlIcon.NIGHT, context.getString(R.string.ov_hrv_last_night), ms(s.lastNightMs), palette.muted)
            addNightIndicator(row, PlIcon.INFO_TREND, context.getString(R.string.ov_hrv_weekly), ms(s.weeklyMs), palette.muted)
            addNightIndicator(row, PlIcon.BASELINE, context.getString(R.string.ov_hrv_balanced),
                s.balancedRange?.let { (lo, hi) -> context.getString(R.string.ov_hrv_range, nf.format(Math.round(lo)), nf.format(Math.round(hi))) } ?: dash,
                palette.muted)
            addNightIndicator(row, PlIcon.INFO_BAND, context.getString(R.string.ov_hrv_status), hrvStatusText(s), palette.muted)
            val time = java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.SHORT)
                .withLocale(context.displayLocale()).withZone(java.time.ZoneId.systemDefault())
                .format(java.time.Instant.ofEpochMilli(s.measuredAtMs))
            note.text = context.getString(R.string.ov_hrv_footer, time)
            card.contentDescription = context.getString(R.string.ov_hrv_title)
        }
        var appliedOnce = false
        var appliedHrv: HrvBandSummary.Summary? = null
        fun apply(summary: HrvBandSummary.Summary?) {
            if (appliedOnce && summary === appliedHrv) return
            appliedOnce = true
            appliedHrv = summary
            fill(summary)
        }
        fun applyAndMaybeLoad() {
            apply(cachedHrv)
            if (!hrvLoaded || System.currentTimeMillis() - cachedHrvAt > NIGHT_CACHE_MS) loadHrv()
        }
        hrvFill = ::apply
        card.addView(row, LayoutParams(-1, -2).apply { topMargin = dp(DesignTokens.SUB_GAP_DP) })
        card.addView(note.apply { gravity = Gravity.END }, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        card.isFocusable = true
        card.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        registerTileRefresh { applyAndMaybeLoad() }
        applyAndMaybeLoad()
        return card
    }

    private fun hrvStatusText(s: HrvBandSummary.Summary): String = when (s.status) {
        HrvBandSummary.Status.BALANCED -> context.getString(R.string.ov_hrv_st_balanced)
        HrvBandSummary.Status.UNBALANCED -> context.getString(R.string.ov_hrv_st_unbalanced)
        HrvBandSummary.Status.LOW -> context.getString(R.string.ov_hrv_st_low)
        HrvBandSummary.Status.POOR -> context.getString(R.string.ov_hrv_st_poor)
        HrvBandSummary.Status.NONE -> context.getString(R.string.ov_hrv_st_none)
        null -> s.statusCode?.let { context.getString(R.string.ov_hrv_st_code, it) } ?: context.getString(R.string.ov_not_computable)
    }

    private var hrvFill: ((HrvBandSummary.Summary?) -> Unit)? = null

    private fun loadHrv() {
        if (hrvLoading) return
        hrvLoading = true
        val app = context.applicationContext
        Thread {
            val summary = try { HrvBandSummary.read(app) } catch (_: Exception) { null }
            cachedHrv = summary
            cachedHrvAt = System.currentTimeMillis()
            hrvLoaded = true
            hrvLoading = false
            post { if (isAttachedToWindow) hrvFill?.invoke(summary) }
        }.start()
    }

    private var nightFill: ((NocturnalOxygen.Summary?) -> Unit)? = null

    private fun loadNight() {
        if (nightLoading) return
        nightLoading = true
        val app = context.applicationContext
        Thread {
            val summary = try {
                val night = NightOxygenReader(app).read(java.time.Instant.now(), java.time.ZoneId.systemDefault())
                NocturnalOxygen.summarize(night.samples, night.start, night.end)
            } catch (_: Exception) { NocturnalOxygen.Summary(false, "Nachtserie nicht lesbar.", 0, null, null, null, null) }
            cachedNight = summary
            cachedNightAt = System.currentTimeMillis()
            nightLoading = false
            post { if (isAttachedToWindow) nightFill?.invoke(summary) }
        }.start()
    }

    private companion object {
        /** Selected sleep night (first report time); kept across the overview's re-renders (#762). */
        @Volatile var selectedSleepNightMs: Long? = null
        /** #1029: the night whose further sleep details are open; null = all folded. Never carried to another night. */
        var sleepDetailsExpandedFor: Long? = null
        private const val SLEEP_CACHE_MS = 60_000L
        private const val LAYOUT_KEY = "layout_v1"
        const val INSIGHT_CACHE_MS = 60_000L
        val insightCache = java.util.concurrent.ConcurrentHashMap<String, Pair<TileInsight, Long>>()
        const val STEP_CACHE_MS = 60_000L
        @Volatile var cachedStepSeries: StepIntervals.Series? = null
        @Volatile var cachedStepAt = 0L
        const val NIGHT_CACHE_MS = 5 * 60_000L
        @Volatile var cachedNight: NocturnalOxygen.Summary? = null
        @Volatile var cachedNightAt = 0L
        @Volatile var cachedHrv: HrvBandSummary.Summary? = null
        @Volatile var cachedHrvAt = 0L
        @Volatile var hrvLoaded = false

    }

    private fun addNightIndicator(parent: LinearLayout, icon: PlIcon, title: String, value: String, color: Int, description: String? = null) {
        val cell = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(3), dp(4), dp(3))
            contentDescription = description ?: "$title: $value"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            addView(android.widget.ImageView(context).apply {
                setImageDrawable(PlIcon.drawable(context, icon, 22, color))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(22), dp(22)))
            addView(label(title, 11f, muted, true).apply { gravity = Gravity.CENTER }, LayoutParams(-1, -2))
            addView(label(value, 12f, ink).apply { gravity = Gravity.CENTER }, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }
        parent.addView(cell, LayoutParams(0, -2, 1f))
    }

    private fun addCardPair(metrics: List<DashboardMetric>, create: (DashboardMetric) -> View) {
        val stacked = resources.configuration.fontScale >= 1.3f
        val row = LinearLayout(context).apply { orientation = if (stacked) VERTICAL else HORIZONTAL }
        metrics.forEachIndexed { index, metric ->
            val view = create(metric)
            row.addView(view,
                if (stacked || metrics.size == 1) LayoutParams(-1, -2).apply {
                    if (index != metrics.lastIndex) bottomMargin = dp(8)
                } else LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    // Tiles of one row share the row height (tallest wins) instead of ragged heights.
                    if (index != metrics.lastIndex) marginEnd = dp(8)
                })
        }
        addView(row, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }

    private fun metricCard(metric: DashboardMetric, accent: Int) = card(metric).apply {
        content.addView(header(metric))
        if (metric.title == "Sauerstoffsättigung · SpO₂") {
            val percent = Regex("^[0-9]+(?= %$)").find(metric.value)?.value?.toIntOrNull()
            val valueLayer = android.widget.FrameLayout(context).apply {
                contentDescription = metric.value
            }
            val displaySettings = SpO2DisplaySettings.read(context)
            valueLayer.addView(SpO2LungView(context, percent, displaySettings.colorFor(percent, palette), palette.track),
                android.widget.FrameLayout.LayoutParams(-1, dp(76), Gravity.CENTER))
            valueLayer.addView(label(MetricText.value(context, metric.value), 22f, accent, true).apply {
                gravity = Gravity.CENTER
                tag = "spo2_value"
            }, android.widget.FrameLayout.LayoutParams(-1, -1))
            content.addView(valueLayer, LayoutParams(-1, dp(76)).apply { topMargin = dp(4) })
        } else {
            content.addView(label(MetricText.value(context, metric.value), 22f, accent, true).apply { tag = "metric_value" },
                LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        val profile = MetricReferenceProfile.forMetric(metric, stepGoal)
        val value = Regex("-?[0-9]+") .find(metric.value)?.value?.toIntOrNull()
        if (profile != null && value != null) {
            content.addView(MetricReferenceScaleView(context, profile, value, accent, ink, muted,
                palette.track, palette.muted), LayoutParams(-1, dp(40)).apply { topMargin = dp(8) })
        }
        attachInsights(this, metric, accent)
    }

    /** Extra information under the value: today's range, 24 h sparkline, 7-day same-time average (loaded in the background). */
    private fun attachInsights(card: MetricCard, metric: DashboardMetric, accent: Int) {
        val measurement = DashboardMeasurement.entries.firstOrNull { it.title == metric.title } ?: return
        val box = LinearLayout(context).apply { orientation = VERTICAL; visibility = View.GONE; tag = "tile_insights_${metric.title}" }
        card.content.addView(box, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        fun render(i: TileInsight) {
            box.removeAllViews()
            if (i.count == 0 && i.fit == null && i.bandDay == null) { box.visibility = View.GONE; return }
            val unit = if (measurement.unit.startsWith("Geräteskala")) "" else measurement.unit
            val nf = TileInsightCalc
            val range = when {
                i.cumulative -> context.getString(R.string.ov_today_value, nf.format(i.current ?: 0.0, unit))
                i.min == i.max -> context.getString(R.string.ov_today_single, nf.format(i.average ?: 0.0, unit), valuesText(i.count))
                else -> context.getString(R.string.ov_today_range, nf.format(i.average ?: 0.0, ""), nf.format(i.min ?: 0.0, ""), nf.format(i.max ?: 0.0, "")) +
                    if (unit.isBlank()) "" else " $unit"
            }
            if (i.count > 0 && !i.cumulative) box.addView(label(range, 11f, muted), LayoutParams(-1, -2))   // counters: the big value already says it
            // a line needs at least two hours with data; otherwise it would only be an empty axis
            if (i.count > 0 && i.hourly.count { it != null } >= 2) box.addView(SparkView(context, accent, palette.track, unit).apply {
                show(i.hourly, java.time.LocalTime.now().hour)
            }, LayoutParams(-1, dp(34)).apply { topMargin = dp(4) })
            // #334: band history (FIT) has its own line and sparkline; its clock is the band's measurement time.
            i.fit?.let { fit ->
                val dayLabel = if (fit.date == java.time.LocalDate.now()) context.getString(R.string.ov_today_word) else fit.date.format(java.time.format.DateTimeFormatter.ofPattern(context.shortDatePattern(false), context.displayLocale()))
                val text = context.getString(R.string.ov_band_history, dayLabel, nf.format(fit.average, ""), nf.format(fit.min, ""), nf.format(fit.max, ""), unit, valuesText(fit.count))
                box.addView(label(text, 11f, muted).apply { tag = "tile_fit_${metric.title}" },
                    LayoutParams(-1, -2).apply { topMargin = dp(if (i.count > 0) 8 else 0) })
                if (fit.hourly.count { it != null } >= 2) box.addView(SparkView(context, accent, palette.track, unit).apply {
                    alpha = 0.7f; tag = "tile_fit_spark_${metric.title}"; show(fit.hourly, java.time.LocalTime.now().hour)
                }, LayoutParams(-1, dp(34)).apply { topMargin = dp(4) })
            }
            // #329: band daily total of active calories (sum over activity types, midnight reset proven on the S10)
            i.bandDay?.let { d ->
                val at = i.bandDayLatestMs?.let { java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(java.time.ZoneId.systemDefault()).format(Instant.ofEpochMilli(it)) } ?: "–"
                box.addView(label(context.getString(R.string.ov_band_active_kcal, nf.format(d.total, ""), at), 11f, muted).apply { tag = "tile_band_day_${metric.title}" },
                    LayoutParams(-1, -2).apply { topMargin = dp(if (i.count > 0) 8 else 0) })
            }
            i.bands?.let { (hi, mid, lo) ->
                box.addView(object : View(context) {
                    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
                    private val r = android.graphics.RectF()
                    override fun onDraw(c: Canvas) {
                        val w = width.toFloat(); var x = 0f
                        listOf(hi to palette.indicator, mid to palette.oxygen, lo to Color.rgb(205, 57, 65)).forEach { (share, col) ->
                            if (share <= 0.0) return@forEach
                            val seg = (share / 100.0).toFloat() * w
                            p.color = col; p.alpha = 200; r.set(x, 0f, x + seg, height.toFloat()); c.drawRoundRect(r, height / 2f, height / 2f, p); x += seg
                        }
                    }
                }.apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                    LayoutParams(-1, dp(7)).apply { topMargin = dp(8) })
                box.addView(label(context.getString(R.string.ov_spo2_bands, hi.toInt(), mid.toInt(), lo.toInt()), 10f, muted),
                    LayoutParams(-1, -2).apply { topMargin = dp(3) })
            }
            if (i.count == 0) { box.visibility = View.VISIBLE; return }   // only band history today: no live week comparison
            val week = i.weekAtThisTime
            val delta = i.deltaToWeek
            val deltaText = delta?.let { d -> "  ${if (d > 0.05) "▲" else if (d < -0.05) "▼" else "●"} ${if (d > 0) "+" else ""}${nf.format(d, "")}" } ?: ""
            val weekText = if (week == null) context.getString(R.string.ov_week_pending, i.weekDays, TileInsightCalc.MIN_WEEK_DAYS)
                else context.getString(R.string.ov_week_now, nf.format(week, unit)) + deltaText
            box.addView(label(weekText, 11f, if (week == null) muted else ink, week != null).apply { if (week != null) contentDescription = context.getString(R.string.ov_week_now_cd, nf.format(week, unit) + deltaText) },
                LayoutParams(-1, -2).apply { topMargin = dp(6) })
            box.visibility = View.VISIBLE
        }
        val key = metric.title
        var appliedInsight: TileInsight? = null
        fun apply(insight: TileInsight) {
            if (appliedInsight == insight) return
            appliedInsight = insight
            render(insight)
        }
        insightRenderers[key] = { insight -> apply(insight) }
        fun maybeLoad() {
            val cached = insightCache[key]
            if (cached != null && System.currentTimeMillis() - cached.second < INSIGHT_CACHE_MS) {
                apply(cached.first)
                return
            }
            if (!insightLoading.add(key)) return
            val requestId = (insightRequestIds[key] ?: 0L) + 1L
            insightRequestIds[key] = requestId
            Thread {
                val insight = try { TileInsightReader(context.applicationContext).read(measurement, java.time.ZoneId.systemDefault(), java.time.Instant.now()) }
                    catch (_: Exception) { null }
                insightLoading.remove(key)
                if (insightRequestIds[key] != requestId) return@Thread
                if (insight != null) {
                    insightCache[key] = insight to System.currentTimeMillis()
                    post {
                        if (isAttachedToWindow) insightRenderers[key]?.invoke(insight)
                    }
                }
            }.start()
        }
        registerTileRefresh { maybeLoad() }
        maybeLoad()
    }

    private fun valuesText(count: Int) = context.getString(if (count == 1) R.string.ov_values_one else R.string.ov_values_many, count)

    private fun card(metric: DashboardMetric) = MetricCard(metric)

    /** Sleep tile plus the band's sleep stages of the last 24 h (#329, owner 26.11.2026: events only, no duration). */
    private fun sleepCard(metric: DashboardMetric) = metricCard(metric, violet).apply {
        val box = LinearLayout(context).apply { orientation = VERTICAL; visibility = View.GONE; tag = "sleep_band_stages" }
        content.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val app = context.applicationContext
        var appliedOnce = false
        var appliedNights: List<SleepStages.Night>? = null
        fun fill(nights: List<SleepStages.Night>) {
            run {
                if (nights.isEmpty()) {
                    val selected = MeasurementDeviceSelectionStore.selectedDeviceId(context)
                    box.removeAllViews()
                    if (selected != null) {
                        box.addView(label(context.getString(R.string.sleep_device_no_stages, selected), 12f, muted).apply {
                            tag = "sleep_device_no_stages"
                        })
                        box.visibility = View.VISIBLE
                    } else box.visibility = View.GONE
                    return@run
                }
                box.findViewWithTag<View>("sleep_device_no_stages")?.let { box.removeAllViews() }
                // #762: the headline must not say "no data" while band stages are shown below (no duration is claimed)
                val onlyBand = nights.all { night -> night.events.all { it.origin == ProjectionOrigin.BAND_FIT } }
                content.findViewWithTag<TextView>("metric_value")?.text =
                    context.getString(if (onlyBand) R.string.sleep_band_value else R.string.sleep_stages_value)
                // the selected night survives the frequent re-renders of the overview
                var index = nights.indexOfFirst { it.firstMs == selectedSleepNightMs }.takeIf { it >= 0 } ?: nights.lastIndex
                fun show() { selectedSleepNightMs = nights[index].firstMs; renderNight(box, nights, index) { index = it; show() } }
                show()
                // #762: tapping the sleep tile picks a night by date (the generic day dialog has no sleep data)
                val zone = ZoneId.systemDefault()
                setOnClickListener {
                    val current = SleepStages.dates(nights[index], zone)?.second ?: java.time.LocalDate.now(zone)
                    android.app.DatePickerDialog(context, { _, y, m, d ->
                        val picked = java.time.LocalDate.of(y, m + 1, d)
                        // the picked day is the morning one wakes up on; only without such a night the evening date counts
                        val found = SleepStages.indexForDay(nights, picked, zone)
                        if (found >= 0) { index = found; show() }
                        else android.widget.Toast.makeText(context, context.getString(R.string.sleep_no_night_on_day), android.widget.Toast.LENGTH_SHORT).show()
                    }, current.year, current.monthValue - 1, current.dayOfMonth).apply {
                        datePicker.maxDate = System.currentTimeMillis()
                        nights.first().firstMs?.let { datePicker.minDate = it - 86_400_000L }
                    }.show()
                }
                box.visibility = View.VISIBLE
            }
        }
        fun apply(nights: List<SleepStages.Night>) {
            if (appliedOnce && nights == appliedNights) return
            appliedOnce = true
            appliedNights = nights
            fill(nights)
        }
        fun applyAndMaybeLoad() {
            val snapshot = SleepCardCache.snapshot()
            val cached = snapshot.nights
            if (cached != null) {
                apply(cached.first)
            } else if (appliedOnce) {
                appliedOnce = false
                appliedNights = null
                box.visibility = View.GONE
            }
            if (cached == null || System.currentTimeMillis() - cached.second >= SLEEP_CACHE_MS) {
                if (!sleepLoading) {
                    sleepLoading = true
                    val token = ++sleepLoadToken
                    val expectedVersion = snapshot.version
                    Thread {
                        val nights = try { SleepStages.nights(SleepStages.read(sleepStageReadPort)) } catch (_: Exception) { emptyList() }
                        val assessments = BandSleepAssessment.read(app)
                        val stats = NightStats.read(app, assessments)
                        val changed = SleepCardCache.publish(expectedVersion,
                            nights to System.currentTimeMillis(), assessments, stats)
                        if (token == sleepLoadToken) {
                            sleepLoading = false
                            if (changed != null) post {
                                if (isAttachedToWindow && token == sleepLoadToken && SleepCardCache.snapshot().version == expectedVersion) {
                                    sleepFill?.invoke(nights)
                                }
                            }
                        }
                    }.start()
                }
            }
        }
        // #737 flicker: the overview re-renders every 5 s; reading the nights each time hid the card for a moment.
        // Show the last known nights at once; re-read them in the background at most once a minute.
        sleepFill = ::apply
        registerTileRefresh { applyAndMaybeLoad() }
        applyAndMaybeLoad()
    }

    /** One night of band sleep stages with navigation to the neighbouring nights (#762). */
    private fun renderNight(box: LinearLayout, nights: List<SleepStages.Night>, index: Int, select: (Int) -> Unit) {
        box.removeAllViews()
        val night = nights[index]
        val zone = ZoneId.systemDefault()
        val locale = context.resources.configuration.locales[0]
        val time = DateTimeFormatter.ofPattern("HH:mm").withZone(zone)
        val day = DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(locale)
        val c = night.counts
        val origins = night.events.map { it.origin }.toSet()
        val bandOnly = origins.isNotEmpty() && origins.all { it == ProjectionOrigin.BAND_FIT }
        val originDetail = night.events.mapNotNull { it.originDetail }.distinct()
        fun originLabel(origin: ProjectionOrigin, detail: List<String>): String = when (origin) {
            ProjectionOrigin.BAND_FIT -> context.getString(R.string.sleep_origin_band_fit)
            ProjectionOrigin.GENERIC_IMPORT -> detail.joinToString(", ").ifBlank { context.getString(R.string.sleep_origin_import) }
            ProjectionOrigin.UNATTRIBUTED_IMPORT -> context.getString(R.string.sleep_origin_unprovenanced)
            ProjectionOrigin.LIVE -> context.getString(R.string.sleep_origin_live)
            ProjectionOrigin.UNKNOWN -> context.getString(R.string.sleep_origin_unknown)
        }
        val originText = origins.sortedBy { it.name }.joinToString(", ") { originLabel(it, originDetail) }
        val qualityText = night.events.map { it.qualityCode }
            .distinct()
            .joinToString(", ") { it ?: context.getString(R.string.sleep_quality_not_stored) }
        val title = if (bandOnly) context.getString(R.string.sleep_band_title)
            else context.getString(R.string.sleep_origin_title, originText)
        box.addView(label(title, 13f, ink, true).apply {
            tag = "sleep_origin_title"
            contentDescription = context.getString(R.string.sleep_provenance_cd, originText, qualityText)
        })
        box.addView(label(context.getString(R.string.sleep_provenance_line, originText, qualityText), 12f, muted).apply {
            tag = "sleep_provenance"
        })
        val nav = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun step(symbol: String, cd: Int, target: Int, tagName: String) = label(symbol, 20f, if (target in nights.indices) palette.accent else muted, true).apply {
            gravity = Gravity.CENTER; minWidth = dp(48); minHeight = dp(48); tag = tagName
            isEnabled = target in nights.indices; isClickable = isEnabled; isFocusable = isEnabled
            alpha = if (isEnabled) 1f else 0.25f // no further night in this direction
            contentDescription = context.getString(cd)
            setOnClickListener { if (target in nights.indices) select(target) }
        }
        nav.addView(step("‹", R.string.sleep_prev_night_cd, index - 1, "sleep_prev_night"), LinearLayout.LayoutParams(dp(48), dp(48)))
        // #762: the night's calendar date(s), never only clock times
        val dateText = SleepStages.dates(night, zone)?.let { (from, to) ->
            if (from == to) context.getString(R.string.sleep_band_day, day.format(from))
            else context.getString(R.string.sleep_band_night, day.format(from), day.format(to))
        } ?: ""
        nav.addView(label(dateText, 13f, ink).apply { tag = "sleep_band_date"; gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, -2, 1f))
        nav.addView(step("›", R.string.sleep_next_night_cd, index + 1, "sleep_next_night"), LinearLayout.LayoutParams(dp(48), dp(48)))
        box.addView(nav)
        box.addView(label(context.getString(R.string.sleep_band_summary, night.events.size,
            time.format(Instant.ofEpochMilli(night.firstMs!!)), time.format(Instant.ofEpochMilli(night.lastMs!!))), 12f, muted))
        box.addView(SleepStageStripView(context, night, palette.track).apply {
            tag = "sleep_band_strip"
            contentDescription = context.getString(R.string.sleep_band_cd, c[1] ?: 0, c[2] ?: 0, c[3] ?: 0, c[4] ?: 0, c[0] ?: 0)
        }, LinearLayout.LayoutParams(-1, dp(88)).apply { topMargin = dp(4) })
        // legend uses exactly the chart's colours and order
        // #1016: two rows of two, each stage followed by its summed duration, so narrow screens never cut text
        val legend = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; tag = "sleep_band_legend" }
        val durations = SleepStages.durationsMs(night)
        val hasStages = durations.isNotEmpty()
        var row: LinearLayout? = null
        SleepStages.LEGEND_ORDER.forEachIndexed { i, code ->
            if (i % 2 == 0) row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }.also { legend.addView(it) }
            val cell = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row!!.addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
            val name = context.getString(when (code) { SleepStages.AWAKE -> R.string.sleep_stage_awake; SleepStages.REM -> R.string.sleep_stage_rem
                SleepStages.LIGHT -> R.string.sleep_stage_light; else -> R.string.sleep_stage_deep })
            cell.addView(View(context).apply { background = GradientDrawable().apply { setColor(SleepStages.COLORS.getValue(code)); cornerRadius = dp(3).toFloat() } },
                LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(4); gravity = Gravity.CENTER_VERTICAL })
            cell.addView(label(name, 12f, ink).apply { tag = "sleep_legend_$code" }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            val hours = SleepStages.formatHours(if (hasStages) durations[code] ?: 0L else null, locale)
            cell.addView(label(hours, 12f, ink, true).apply { tag = "sleep_hours_$code" }, LinearLayout.LayoutParams(-2, -2))
        }
        if (hasStages) {
            val asleep = durations.filterKeys { it != SleepStages.AWAKE }.values.sum()
            box.addView(label(context.getString(R.string.sleep_band_total, SleepStages.formatHours(asleep, locale)), 12f, ink)
                .apply { tag = "sleep_band_total" }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        box.addView(legend, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        // #1029: score and quality stay visible; everything below is folded and opened per night
        val details = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; tag = "sleep_details" }
        val sleepCache = SleepCardCache.snapshot()
        // Band-only assessment/scores are never shown for generic or unknown-origin sleep data.
        if (bandOnly) BandSleepAssessment.forNight(sleepCache.assessments, night.firstMs, night.lastMs)?.let {
            renderAssessment(box, details, it, time, locale, sleepCache)
        }
        details.addView(label(context.getString(R.string.sleep_band_legend, c[1] ?: 0, c[2] ?: 0, c[3] ?: 0, c[4] ?: 0, c[0] ?: 0), 11f, muted)
            .apply { tag = "sleep_band_changes" }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        details.addView(label(context.getString(if (bandOnly) R.string.sleep_band_note else R.string.sleep_generic_note),
            11f, muted).apply { tag = "sleep_band_note" })
        val expanded = sleepDetailsExpandedFor == night.firstMs
        details.visibility = if (expanded) View.VISIBLE else View.GONE
        box.addView(label(context.getString(if (expanded) R.string.sleep_details_hide else R.string.sleep_details_show), 13f, palette.accent, true).apply {
            tag = "sleep_details_toggle"
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            isClickable = true; isFocusable = true
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            }
            setOnClickListener {
                sleepDetailsExpandedFor = if (expanded) null else night.firstMs
                renderNight(box, nights, index, select)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        box.addView(details, LinearLayout.LayoutParams(-1, -2))
    }

    /** #1016: the band's own sleep assessment (device values only; no vendor texts, no own estimates). */
    private fun renderAssessment(box: LinearLayout, details: LinearLayout, a: BandSleepAssessment.Night,
                                 time: DateTimeFormatter, locale: java.util.Locale, sleepCache: SleepCardCache.Snapshot) {
        fun word(score: Int) = context.getString(when (BandSleepAssessment.band(score)) {
            BandSleepAssessment.Band.EXCELLENT -> R.string.sleep_word_excellent; BandSleepAssessment.Band.GOOD -> R.string.sleep_word_good
            BandSleepAssessment.Band.FAIR -> R.string.sleep_word_fair; BandSleepAssessment.Band.POOR -> R.string.sleep_word_poor })
        val section = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; tag = "sleep_assessment" }
        var target = section
        fun line(text: String, tagName: String, color: Int = ink, bold: Boolean = false) =
            target.addView(label(text, 12f, color, bold).apply { tag = tagName }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        a.score?.let { line(context.getString(R.string.sleep_score_line, it, word(it)), "sleep_score", ink, true) }
        a.quality?.let { line(context.getString(R.string.sleep_quality_line, it, word(it)), "sleep_quality") }
        box.addView(section, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        val more = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; tag = "sleep_assessment_details" }
        target = more
        line(context.getString(R.string.sleep_window_line, time.format(Instant.ofEpochMilli(a.startMs)), time.format(Instant.ofEpochMilli(a.endMs)),
            SleepStages.formatHours(a.endMs - a.startMs, locale)), "sleep_window", muted)
        listOf(R.string.sleep_factor_duration to a.durationScore, R.string.sleep_factor_deep to a.deepScore,
            R.string.sleep_factor_light to a.lightScore, R.string.sleep_factor_rem to a.remScore, R.string.sleep_factor_awake to a.awakeScore)
            .forEach { (name, v) -> v?.let { line(context.getString(R.string.sleep_factor_line, context.getString(name), it, word(it)), "sleep_factor_$name") } }
        a.avgStress?.let { line(context.getString(R.string.sleep_stress_line, String.format(locale, "%.0f", it)), "sleep_stress") }
        a.awakenings?.let { line(context.getString(R.string.sleep_awakenings_line, it), "sleep_awakenings") }
        a.restlessMoments?.let { line(context.getString(R.string.sleep_restless_line, it), "sleep_restless", muted) }
        sleepCache.nightStats[a.startMs]?.takeUnless { it.isEmpty }?.let { st ->
            fun f(v: Double, digits: Int) = String.format(locale, "%.${digits}f", v)
            line(context.getString(R.string.night_stats_title), "night_stats_title", ink, true)
            st.avgHeartRate?.let { line(context.getString(R.string.night_hr_line, f(it, 0)), "night_hr") }
            st.avgSpo2?.let { avg -> line(context.getString(R.string.night_spo2_line, f(avg, 0), f(st.minSpo2 ?: avg, 0)), "night_spo2") }
            st.avgRespiration?.let { avg -> line(context.getString(R.string.night_resp_line, f(avg, 1), f(st.minRespiration ?: avg, 1)), "night_resp") }
            st.hrvLastNight?.let { line(context.getString(R.string.night_hrv_line, f(it, 0)), "night_hrv") }
            st.skinTempDeviation?.let { line(context.getString(R.string.night_skin_line, (if (it > 0) "+" else "") + f(it, 1)), "night_skin") }
        }
        line(context.getString(R.string.sleep_assessment_note), "sleep_assessment_note", muted)
        details.addView(more, LinearLayout.LayoutParams(-1, -2))
    }

    private fun receptionLabel(f: ReceptionFreshness) = when (f) {
        ReceptionFreshness.UNKNOWN -> context.getString(R.string.reception_unknown)
        ReceptionFreshness.FRESH -> context.getString(R.string.reception_fresh)
        ReceptionFreshness.RECENT -> context.getString(R.string.reception_recent)
        ReceptionFreshness.DELAYED -> context.getString(R.string.reception_delayed)
        ReceptionFreshness.OLD -> context.getString(R.string.reception_old)
    }

    private inner class MetricCard(metric: DashboardMetric) : android.widget.FrameLayout(context) {
        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP))
        }

        init {
            // Thin frame instead of a dot: its colour is the age of the last reception; tiles whose source is
            // not validated get a second, violet frame inside it.
            val freshness = ReceptionFreshness.of(metric.receivedAt, Instant.now())
            val frameColor = when (freshness) {
                ReceptionFreshness.FRESH -> Color.rgb(31, 166, 113)
                ReceptionFreshness.RECENT -> Color.rgb(207, 166, 19)
                ReceptionFreshness.DELAYED -> Color.rgb(228, 112, 30)
                else -> palette.track
            }
            val base = GradientDrawable().apply {
                setColor(palette.card); cornerRadius = dp(DesignTokens.SUB_CORNER_DP).toFloat(); setStroke(dp(1) + 1, frameColor)
            }
            val unvalidated = UnvalidatedFeatures.isUnvalidated(metric.title)
            background = if (unvalidated) {
                val inner = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT); cornerRadius = dp(15).toFloat()
                    setStroke(dp(1) + 1, UnvalidatedFeatures.color(palette.dark))
                }
                android.graphics.drawable.LayerDrawable(arrayOf(base, inner)).apply { setLayerInset(1, dp(4), dp(4), dp(4), dp(4)) }
            } else base
            tag = "dashboard_metric_${metric.title}"
            contentDescription = context.getString(R.string.metric_last_reception_cd, MetricText.title(context, metric.title), MetricText.value(context, metric.value), receptionLabel(freshness))
            if (unvalidated) contentDescription = contentDescription.toString() + DomainText.tr(context, UnvalidatedFeatures.ACCESSIBILITY_SUFFIX)
            ViewCompat.setScreenReaderFocusable(this, false)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val show = openDay
            if (show != null && metric.title != "Ground Rules") {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                isFocusable = true
                setOnClickListener { show(metric.title) }
            }
            addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
            val indicator = ReceptionIndicatorView(context, metric, stepGoal).apply {
                tag = "reception_indicator_${metric.title}"
            }
            addView(indicator, android.widget.FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(4)
                marginEnd = dp(4)
            })
        }
    }

    private fun header(metric: DashboardMetric) = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(0, 0, dp(18), 0)
        addView(PlIcon.view(context, DashboardMetricIconView.iconFor(metric.title), DesignTokens.TITLE_ICON_DP, iconColor(metric.title)).apply {
            tag = "dashboard_metric_icon_${metric.title}"
        }, LayoutParams(dp(DesignTokens.TITLE_ICON_DP), dp(DesignTokens.TITLE_ICON_DP)).apply { marginEnd = dp(DesignTokens.TITLE_ICON_GAP_DP) })
        // The long SpO₂ title broke mid-word in a half-width card; show the short name, keep the full one for accessibility.
        addView(label(MetricText.shortTitle(context, metric.title), DesignTokens.SUB_TITLE_SP, ink, true).apply {
            tag = "dashboard_metric_title_${metric.title}"
            DesignTokens.heading(this, DesignTokens.SUB_TITLE_SP, ink)
            // Wrap on word boundaries as far as the available width allows, rather than truncating the title.
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            contentDescription = MetricText.title(context, metric.title)
        }, LayoutParams(0, -2, 1f))
    }

    /** Short visible names; long words broke mid-word in half-width cards. The full title stays the accessibility name. */
    private fun displayTitle(title: String) = when (title) {
        "Sauerstoffsättigung · SpO₂" -> "SpO₂"
        "Moderate Intensitätsminuten" -> "Intensität moderat"
        "Intensive Intensitätsminuten" -> "Intensität hoch"
        "Kalorien gesamt (Gerätewert)" -> "Kalorien gesamt"
        "Kalorien aktiv (Gerätewert)" -> "Kalorien aktiv"
        else -> title
    }

    private fun iconColor(title: String) = when {
        title.contains("Herzfrequenz", true) || title.contains("Ruhepuls", true) -> palette.pulse
        title.contains("SpO₂", true) || title.contains("Sauerstoff", true) -> palette.oxygen
        title.contains("Schritt", true) -> palette.indicator
        title.contains("Schlaf", true) -> palette.accent
        else -> palette.accent
    }

    private fun heading(title: String) {
        val view = label(title, DesignTokens.GROUP_TITLE_SP, ink, true)
        ViewCompat.setAccessibilityHeading(view, true)
        addView(view, LayoutParams(-1, -2).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })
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

/** Subdued oxygen-fill silhouette. It conveys only the received percent, never signal quality or a diagnosis.
 * Blueprint O01 defines finger-oximeter context, not clinical bands for CIRQA wrist readings.
 */
@SuppressLint("ViewConstructor")
internal class SpO2LungView(
    context: Context,
    percent: Int?,
    private val neutralColor: Int,
    private val trackColor: Int
) : View(context) {
    val fillFraction: Float? = percent?.takeIf { it in 1..100 }?.div(100f)
    val fillColor: Int = neutralColor
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lung = android.graphics.Path()

    init {
        contentDescription = if (fillFraction != null) context.getString(R.string.ov_lung_cd, percent) else context.getString(R.string.ov_lung_nodata_cd)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val scale = minOf(w / 64f, h / 76f)
        val left = (w - 64f * scale) / 2f
        val top = (h - 76f * scale) / 2f
        val save = canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        lung.reset()
        // Trachea and paired lung lobes, drawn as one continuous silhouette.
        lung.moveTo(28f, 5f); lung.lineTo(36f, 5f); lung.lineTo(36f, 29f)
        lung.cubicTo(40f, 28f, 46f, 18f, 53f, 21f)
        lung.cubicTo(61f, 24f, 63f, 40f, 60f, 57f)
        lung.cubicTo(58f, 69f, 50f, 74f, 43f, 70f)
        lung.cubicTo(37f, 67f, 37f, 56f, 36f, 45f)
        lung.lineTo(32f, 40f); lung.lineTo(28f, 45f)
        lung.cubicTo(27f, 56f, 27f, 67f, 21f, 70f)
        lung.cubicTo(14f, 74f, 6f, 69f, 4f, 57f)
        lung.cubicTo(1f, 40f, 3f, 24f, 11f, 21f)
        lung.cubicTo(18f, 18f, 24f, 28f, 28f, 29f)
        lung.close()
        paint.style = Paint.Style.FILL
        paint.color = trackColor
        paint.alpha = 38
        canvas.drawPath(lung, paint)
        paint.alpha = 255
        fillFraction?.let { fraction ->
            val fillSave = canvas.save()
            canvas.clipPath(lung)
            canvas.clipRect(0f, 76f * (1f - fraction), 64f, 76f)
            paint.color = fillColor
            paint.alpha = 74
            canvas.drawRect(0f, 0f, 64f, 76f, paint)
            paint.alpha = 255
            canvas.restoreToCount(fillSave)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.2f
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = fillColor
        paint.alpha = 88
        canvas.drawPath(lung, paint)
        canvas.restoreToCount(save)
    }
}

/** Small, individually accessible tap target; only the drawn dot changes with reception age. */
@SuppressLint("ViewConstructor")
private class ReceptionIndicatorView(
    context: Context,
    private val metric: DashboardMetric,
    private val stepGoal: Int?
) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val palette = AppPalette.of(context)
    private val state = ReceptionFreshness.of(metric.receivedAt, Instant.now())

    init {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.ov_reception_cd, MetricText.title(context, metric.title), state.label())
        setOnClickListener { showDetails() }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Quiet info icon only (PulseLibre icon system); reception age is shown by the tile frame colour.
        val d = icon ?: androidx.core.content.ContextCompat.getDrawable(context, PlIcon.INFO.res)!!.mutate().also {
            androidx.core.graphics.drawable.DrawableCompat.setTint(it, palette.muted); icon = it
        }
        val size = (16f * density).toInt()
        val left = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) (6f * density).toInt() else width - size - (6f * density).toInt()
        val top = (6f * density).toInt()
        d.setBounds(left, top, left + size, top + size)
        d.alpha = 190
        d.draw(canvas)
    }

    private var icon: android.graphics.drawable.Drawable? = null

    private fun showDetails() {
        val now = Instant.now()
        val currentState = ReceptionFreshness.of(metric.receivedAt, now)
        val timestamp = metric.receivedAt
        val received = timestamp?.let {
            val local = DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(context.displayLocale(), "yMdHmsz"), context.displayLocale())
                .withZone(ZoneId.systemDefault()).format(it)
            val seconds = Duration.between(it, now).seconds.coerceAtLeast(0)
            val age = when {
                seconds < 60 -> context.getString(R.string.ov_recv_seconds, seconds.toInt())
                seconds < 3600 -> context.getString(R.string.ov_recv_minutes, (seconds / 60).toInt())
                else -> context.getString(R.string.ov_recv_hours, (seconds / 3600).toInt())
            }
            context.getString(R.string.ov_recv_at, local, age)
        } ?: context.getString(R.string.ov_recv_none)
        val details = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(8))
        }
        fun row(symbol: String, text: String, color: Int = palette.ink, url: String? = null) {
            val icon = MetricInfoIconMapping.forSymbol(symbol)
            val line = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            line.addView(PlIcon.view(context, icon, 18, if (url == null) palette.muted else palette.accent),
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
            line.addView(TextView(context).apply {
                this.text = text
                textSize = 14f
                setTextColor(if (url == null) color else palette.accent)
                if (url != null) {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        try { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                        catch (_: Exception) { /* Keep the source readable if no browser is available. */ }
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            details.addView(line)
        }
        val profile = MetricReferenceProfile.forMetric(metric, stepGoal)
        row("■", "${MetricText.title(context, metric.title)}  ·  ${MetricText.value(context, metric.value)}")
        if (profile != null) {
            row("▬", context.getString(R.string.ov_scale, profile.minimum.toString(), profile.maximum.toString(), DomainText.tr(context, profile.unit)), palette.muted)
            if (profile.referenceMinimum != null && profile.referenceMaximum != null) {
                row("▰", "${profile.referenceMinimum}–${profile.referenceMaximum} ${DomainText.tr(context, profile.unit)}  ·  ${DomainText.tr(context, profile.referenceLabel ?: "")}", palette.muted)
            }
            profile.sourceName?.let { row("↗", context.getString(R.string.ov_source, it), palette.accent, profile.sourceUrl) }
            if (metric.title == "Sauerstoffsättigung · SpO₂") {
                val displayBands = SpO2DisplaySettings.read(context)
                row("▰", context.getString(R.string.ov_preview, displayBands.bandLabel(context)), palette.muted)
                row("⏳", context.getString(if (displayBands.colorBandsEnabled) R.string.ov_spo2_scale_on else R.string.ov_spo2_scale_off), palette.muted)
            }
            row("⚠", DomainText.tr(context, profile.caveat), palette.muted)
        } else if (metric.title == "Moderate Intensitätsminuten" || metric.title == "Intensive Intensitätsminuten") {
            row("▱", context.getString(R.string.ov_who), palette.muted)
            row("↗", context.getString(R.string.ov_source, context.getString(R.string.ov_who_name)), palette.accent, "https://www.who.int/initiatives/behealthy/physical-activity")
            row("⚠", context.getString(R.string.ov_cirqa_period), palette.muted)
        } else {
            row("▱", DomainText.tr(context, metric.note), palette.muted)
            row("⚠", context.getString(R.string.ov_no_norm), palette.muted)
        }
        row("◷", received, palette.muted)
        row("●", context.getString(R.string.ov_reception_state, currentState.label()), palette.muted)
        row("i", context.getString(R.string.ov_dot_hint), palette.muted)
        AlertDialog.Builder(context).setTitle("ⓘ  ${MetricText.title(context, metric.title)}").setView(details)
            .setPositiveButton(context.getString(R.string.action_close), null).show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    fun ReceptionFreshness.label() = when (this) {
        ReceptionFreshness.UNKNOWN -> context.getString(R.string.reception_unknown)
        ReceptionFreshness.FRESH -> context.getString(R.string.reception_fresh)
        ReceptionFreshness.RECENT -> context.getString(R.string.reception_recent)
        ReceptionFreshness.DELAYED -> context.getString(R.string.reception_delayed)
        ReceptionFreshness.OLD -> context.getString(R.string.reception_old)
    }
}

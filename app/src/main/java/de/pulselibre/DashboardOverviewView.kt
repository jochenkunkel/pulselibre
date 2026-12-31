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
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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

private fun optionalUnavailable(context: Context, feature: DashboardTileFeature): String =
    context.getString(
        R.string.dash_optional_unavailable,
        DashboardTileCatalog.featureLabel(context, feature),
        context.getString(R.string.dash_unavailable),
    )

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
    /** Test/benchmark seam for the single batched statistics read; production uses the SQLite batch port. */
    internal var tileBatchReadPort: DashboardTileBatchReadPort? = null
    private var currentBatch: MutableList<PendingTile>? = null
    @Volatile private var batchGeneration = 0

    private data class CachedTile(val dataKey: String, val view: View, val refreshHooks: List<() -> Unit>)

    /** UI-owned reuse cache: unchanged tiles keep their views and batch state across 5s refreshes. */
    private val tileCache = LinkedHashMap<String, CachedTile>()
    private val usedTileKeys = HashSet<String>()
    private var buildingTileHooks: MutableList<() -> Unit>? = null
    @Volatile private var stepLoading = false
    @Volatile private var stepLoadToken = 0L
    @Volatile private var nightLoading = false
    @Volatile private var nightLoadToken = 0L
    @Volatile private var hrvLoading = false
    @Volatile private var hrvLoadToken = 0L
    @Volatile private var sleepLoading = false
    @Volatile private var sleepLoadToken = 0L
    private var sleepFill: (() -> Unit)? = null
    private var hasRendered = false
    private var renderedEnvironmentKey: String? = null
    @Volatile private var wasAttached = false
    /** Test seam to exercise a throwing refresh hook without a synthetic product tile. */
    internal var refreshHookFailureForTest: ((String) -> Unit)? = null

    private data class PendingTile(
        val cacheKey: String,
        val item: DashboardTileBatchItem,
        val target: View,
        val render: (DashboardTileStatistics) -> Unit,
        val renderUnavailable: (Boolean) -> Unit,
    )

    init {
        orientation = VERTICAL
        // Drop a legacy manual mode left by older app versions; mode is now step-derived.
        context.getSharedPreferences("dashboard_display", Context.MODE_PRIVATE).edit()
            .remove("pulse_context").apply()
    }

    private var lastMetrics: List<DashboardMetric> = emptyList()
    private var lastActivity: StepActivityEstimate = StepActivityEstimate.UNKNOWN
    private val displayPrefs get() = context.getSharedPreferences("dashboard_display", Context.MODE_PRIVATE)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        wasAttached = true
    }

    /** Test seam: seed the shared night summary without touching SQLite/clock state. */
    internal fun seedNightCacheForTest(summary: NocturnalOxygen.Summary) {
        cachedNight = summary
        cachedNightAt = System.currentTimeMillis()
        cachedNightGeneration = DashboardTileStatisticsCache.currentGeneration()
    }

    internal fun clearNightCacheForTest() {
        cachedNight = null
        cachedNightAt = 0L
        cachedNightGeneration = -1L
    }

    /** A late batch result may only mutate a still-attached, still-owned tile target. */
    private fun canDeliver(target: View): Boolean {
        if (wasAttached && !isAttachedToWindow) return false
        var current: View? = target
        while (current != null) {
            if (current === this) return true
            current = current.parent as? View
        }
        return false
    }

    fun render(allMetrics: List<DashboardMetric>, activity: StepActivityEstimate = StepActivityEstimate.UNKNOWN) {
        lastMetrics = allMetrics; lastActivity = activity
        val environmentKey = tileEnvironmentKey()
        usedTileKeys.clear()
        val batchToken = synchronized(this) {
            ++batchGeneration to DashboardTileStatisticsCache.nextRequestSequence()
        }
        val metrics = applyLocalStepGoal(allMetrics,
            context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).getString("step_goal", null),
            StepGoalSettings.dynamicCap(context))
        stepGoal = metrics.firstOrNull { it.title == "Schrittziel" }?.value?.toIntOrNull()
        val overview = dashboardOverview(metrics)
        val keys = DashboardTileCatalog.defaultKeys(overview)
        val entries = DashboardTilePreferences.readLayout(context, keys)
        val storedConfigs = DashboardTilePreferences.readConfigs(context)
        val storedFeatureConfigs = keys.associateWith { id -> DashboardTilePreferences.featuresFor(storedConfigs, id) }
        val canonicalDevice = MeasurementDeviceSelectionStore.read(context) is CanonicalDeviceSelection.Device
        val configs = storedFeatureConfigs.mapValues { (_, features) ->
            if (canonicalDevice) features - CANONICAL_DEVICE_UNSUPPORTED_FEATURES else features
        }
        val now = Instant.now()
        detachCachedTiles()
        removeAllViews()
        val pending = ArrayList<PendingTile>()
        currentBatch = pending
        try {
            addBandActivityBanner()
            if (DashboardLayout.isDefault(entries, keys)) renderDefault(overview, activity, configs, now)
            else renderCustom(overview, activity, entries, configs, now)
            // N11: the customization dialog receives the unfiltered stored choices so saving in canonical
            // device mode cannot permanently delete FIT-only options that are merely hidden from rendering.
            addCustomizeButton(entries, storedFeatureConfigs)
        } finally {
            currentBatch = null
        }
        pruneUnusedTiles()
        renderedEnvironmentKey = environmentKey
        hasRendered = true
        flushTileBatch(pending, batchToken.first, batchToken.second)
    }

    /**
     * Configuration changes such as rotation or width/font changes are handled without activity recreation in
     * MainActivity; re-render when the visible environment identity changed so reused tiles (e.g. night/HRV grid)
     * are rebuilt with the new configuration.
     */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && w > 0 && w != oldw && isAttachedToWindow && hasRendered) {
            val currentKey = tileEnvironmentKey()
            if (currentKey != renderedEnvironmentKey) {
                post {
                    if (isAttachedToWindow && tileEnvironmentKey() != renderedEnvironmentKey) {
                        render(lastMetrics, lastActivity)
                    }
                }
            }
        }
    }

    private fun detachCachedTiles() {
        tileCache.values.forEach { tile -> (tile.view.parent as? ViewGroup)?.removeView(tile.view) }
    }

    private fun pruneUnusedTiles() {
        val iterator = tileCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in usedTileKeys) {
                (entry.value.view.parent as? ViewGroup)?.removeView(entry.value.view)
                if (entry.key == "special:steps") stepBarsTarget = null
                if (entry.key == "special:night") nightFill = null
                if (entry.key == "special:hrv") hrvFill = null
                if (entry.key == "special:sleep") sleepFill = null
                iterator.remove()
            }
        }
    }

    private fun <T : View> obtainTile(key: String, dataKey: String, create: () -> T): T {
        usedTileKeys += key
        var existing = tileCache[key]
        if (existing != null && existing.dataKey == dataKey) {
            (existing.view.parent as? ViewGroup)?.removeView(existing.view)
            var hookFailed = false
            existing.refreshHooks.forEach { hook ->
                try {
                    refreshHookFailureForTest?.invoke(key)
                    hook()
                } catch (failure: Exception) {
                    hookFailed = true
                    DashboardTileBatchDiagnostics.recordHookFailure(key, failure)
                }
            }
            if (!hookFailed) {
                @Suppress("UNCHECKED_CAST")
                return existing.view as T
            }
            // A failing refresh hook is never treated as a successful refresh of the stale view: rebuild cleanly.
            tileCache.remove(key)
            existing = null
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

    private fun featureKey(config: Set<DashboardTileFeature>): String =
        config.sortedBy { it.ordinal }.joinToString(",") { it.key }

    /**
     * Identity shared by tiles that depend on device/theme/configuration invalidation; data generation is refreshed
     * in-place. Width/font/locale/orientation belong here so reused special tiles rebuild their adaptive layouts
     * (notably the night/HRV indicator grid) on rotation or narrow/large-font changes.
     */
    private fun tileEnvironmentKey(): String {
        val app = context.applicationContext
        val selection = MeasurementDeviceSelectionStore.selectedDeviceId(app) ?: "cirqa"
        val config = resources.configuration
        val metrics = resources.displayMetrics
        val locale = config.locales[0].toLanguageTag()
        return "$selection|${palette.dark}|${config.screenWidthDp}|${config.screenHeightDp}|" +
            "${config.orientation}|${config.fontScale}|" +
            "${config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK}|$locale|" +
            "${metrics.widthPixels}x${metrics.heightPixels}|${metrics.density}"
    }

    private fun pulseHintKey(metric: DashboardMetric): String {
        val rec = context.getSharedPreferences(CirqaContinuousRecordingService.PREFS, Context.MODE_PRIVATE)
        val hint = WearInference.secondsWithoutPulse(
            RecorderStatus.isRunning(rec),
            metric.receivedAt?.toEpochMilli(),
            rec.getLong(CirqaContinuousRecordingService.KEY_LAST_READING_MS, 0L).takeIf { it > 0 },
            System.currentTimeMillis(),
        )
        return if (hint == null) "0" else "1:${metric.receivedAt?.toEpochMilli() ?: 0}"
    }

    private fun metricDataKey(
        metric: DashboardMetric,
        accent: Int,
        config: Set<DashboardTileFeature>,
        now: Instant,
        stepGoalSensitive: Boolean = false,
    ): String = buildString {
        append(metric.title).append('|').append(metric.value).append('|').append(metric.note).append('|')
        append(metric.receivedAt?.toEpochMilli()).append('|').append(ReceptionFreshness.of(metric.receivedAt, now).name)
        append('|').append(accent).append('|').append(featureKey(config)).append('|').append(tileEnvironmentKey())
        if (stepGoalSensitive) append('|').append(stepGoal)
        if (metric.title == "Sauerstoffsättigung · SpO₂") append('|').append(SpO2DisplaySettings.read(context))
        if (UnvalidatedFeatures.isUnvalidated(metric.title)) append("|unvalidated")
    }

    private fun metricTile(metric: DashboardMetric, accent: Int, config: Set<DashboardTileFeature>, now: Instant): MetricCard {
        val id = DashboardTileCatalog.idForTitle(metric.title) ?: metric.title
        val stepSensitive = id == DashboardTileCatalog.STEPS || metric.title == "Schritte (Tageszähler)"
        val dataKey = metricDataKey(metric, accent, config, now, stepSensitive)
        return obtainTile("metric:$id", dataKey) { metricCard(metric, accent, config) }
    }

    private fun pulseTile(metric: DashboardMetric, activity: StepActivityEstimate, config: Set<DashboardTileFeature>, now: Instant): MetricCard {
        val dataKey = metricDataKey(metric, palette.pulse, config, now) +
            "|activity=" + activity.toString() + "|pulseHint=" + pulseHintKey(metric)
        return obtainTile("metric:${DashboardTileCatalog.HEART}", dataKey) { pulseCard(metric, activity, config) }
    }

    private fun stepTile(steps: DashboardMetric, goal: DashboardMetric, config: Set<DashboardTileFeature>, now: Instant): View {
        val dataKey = buildString {
            append(steps.title).append('|').append(steps.value).append('|').append(steps.note).append('|')
            append(steps.receivedAt?.toEpochMilli()).append('|').append(ReceptionFreshness.of(steps.receivedAt, now).name)
            append('|').append(goal.value).append('|').append(goal.note).append('|').append(stepGoal)
            append('|').append(featureKey(config)).append('|').append(tileEnvironmentKey())
        }
        return obtainTile("special:steps", dataKey) { stepCard(steps, goal, config) }
    }

    private fun sleepTile(metric: DashboardMetric, config: Set<DashboardTileFeature>, now: Instant): MetricCard {
        val dataKey = metricDataKey(metric, violet, config, now)
        return obtainTile("special:sleep", dataKey) { sleepCard(metric, config) }
    }

    private fun nightTile(config: Set<DashboardTileFeature>): View =
        obtainTile("special:night", "night|${featureKey(config)}|${tileEnvironmentKey()}") { nightOxygenCard(config) }

    private fun hrvTile(config: Set<DashboardTileFeature>): View =
        obtainTile("special:hrv", "hrv|${featureKey(config)}|${tileEnvironmentKey()}") { hrvCard(config) }

    /** One background thread and one database session for all visible numeric tiles of this render pass (B11). */
    private fun flushTileBatch(pending: List<PendingTile>, generation: Int, requestSequence: Long) {
        if (pending.isEmpty()) return
        val items = pending.map { it.item }
        val app = context.applicationContext
        val port = tileBatchReadPort ?: DatabaseDashboardTileBatchReadPort(app)
        val goal = stepGoal
        Thread {
            val zone = ZoneId.systemDefault()
            val now = Instant.now()
            var failed = false
            val results = try { port.read(items, now, zone, goal) } catch (_: Exception) {
                failed = true
                emptyList()
            }
            val byKey = results.associateBy { it.key }
            val deliveries = pending.map { entry -> entry to byKey[entry.item.key]?.stats }
            // N2: cache-write and current-generation check are atomic with render() increments; a late older batch can
            // neither overwrite the cache entry of a newer render nor reach the UI.
            var accepted = false
            synchronized(this@DashboardOverviewView) {
                if (generation == batchGeneration) {
                    deliveries.forEach { (entry, stats) ->
                        if (stats != null) DashboardTileStatisticsCache.put(entry.cacheKey, stats, requestSequence)
                    }
                    accepted = true
                }
            }
            if (!accepted) return@Thread
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (generation != batchGeneration) return@post
                deliveries.forEach { (entry, stats) ->
                    if (!canDeliver(entry.target)) return@forEach
                    // N3: missing/empty results and read errors render a visible unavailable state, never invisible
                    // reserved placeholder rows. The flag distinguishes read error from missing data where possible.
                    if (stats != null) entry.render(stats) else entry.renderUnavailable(failed)
                }
            }
        }.start()
    }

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

    private fun features(configs: Map<String, Set<DashboardTileFeature>>, id: String): Set<DashboardTileFeature> =
        configs[id] ?: DashboardTileCatalog.defaultFeatures(id)

    private fun renderDefault(
        overview: DashboardOverview,
        activity: StepActivityEstimate,
        configs: Map<String, Set<DashboardTileFeature>>,
        now: Instant,
    ) {
        addCardPair(overview.vitalSigns) { metric ->
            val cfg = metric.title.takeIf { it == "Herzfrequenz" }?.let { features(configs, DashboardLayout.HEART) }
                ?: features(configs, DashboardLayout.SPO2)
            if (metric.title == "Herzfrequenz") pulseTile(metric, activity, cfg, now)
            else metricTile(metric, palette.oxygen, cfg, now)
        }
        addView(sleepTile(overview.sleep, features(configs, DashboardLayout.SLEEP), now),
            LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        addView(nightTile(features(configs, DashboardLayout.NIGHT)),
            LayoutParams(-1, -2).apply { bottomMargin = dp(DesignTokens.SUB_GAP_DP) })
        addView(hrvTile(features(configs, DashboardLayout.HRV)),
            LayoutParams(-1, -2).apply { bottomMargin = dp(DesignTokens.SUB_GAP_DP) })
        // #812: no "Heute auf einen Blick" / "Tagesstand" / "Weitere Gesundheitswerte" headings (the tiles say it)
        addView(stepTile(overview.steps, overview.stepGoal, features(configs, DashboardLayout.STEPS), now),
            LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        overview.details.chunked(2).forEach { pair ->
            addCardPair(pair) { metric ->
                val id = DashboardTileCatalog.idForTitle(metric.title)
                val cfg = if (id != null) features(configs, id) else emptySet()
                metricTile(metric, ink, cfg, now)
            }
        }
    }

    /** User layout (#267): favourites first under "Im Fokus", hidden tiles omitted, half-width tiles pair up. */
    private fun renderCustom(
        overview: DashboardOverview,
        activity: StepActivityEstimate,
        entries: List<DashboardLayout.Entry>,
        configs: Map<String, Set<DashboardTileFeature>>,
        now: Instant,
    ) {
        val byKey = (overview.vitalSigns + overview.details).associateBy { DashboardTileCatalog.idForTitle(it.title) ?: it.title }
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
                    key == DashboardLayout.SLEEP -> addView(sleepTile(overview.sleep, features(configs, DashboardLayout.SLEEP), now),
                        LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    key == DashboardLayout.NIGHT -> addView(nightTile(features(configs, DashboardLayout.NIGHT)),
                        LayoutParams(-1, -2).apply { bottomMargin = dp(DesignTokens.SUB_GAP_DP) })
                    key == DashboardLayout.HRV -> addView(hrvTile(features(configs, DashboardLayout.HRV)),
                        LayoutParams(-1, -2).apply { bottomMargin = dp(DesignTokens.SUB_GAP_DP) })
                    key == DashboardLayout.STEPS -> addView(stepTile(overview.steps, overview.stepGoal, features(configs, DashboardLayout.STEPS), now),
                        LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    else -> addCardPair(row.mapNotNull { byKey[it] }) { metric ->
                        val id = DashboardTileCatalog.idForTitle(metric.title)
                        val cfg = if (id != null) features(configs, id) else emptySet()
                        when (metric.title) {
                            "Herzfrequenz" -> pulseTile(metric, activity, cfg, now)
                            "Sauerstoffsättigung · SpO₂" -> metricTile(metric, palette.oxygen, cfg, now)
                            else -> metricTile(metric, ink, cfg, now)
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

    private fun addCustomizeButton(entries: List<DashboardLayout.Entry>, configs: Map<String, Set<DashboardTileFeature>>) {
        addView(label(context.getString(R.string.ov_customize), 13f, palette.accent, true).apply {
            tag = "dashboard_customize"
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            isClickable = true; isFocusable = true
            contentDescription = context.getString(R.string.ov_customize_cd)
            setOnClickListener {
                var pendingEntries = entries
                showDashboardCustomize(context, entries,
                    onSave = { saved -> pendingEntries = saved },
                    onReset = {
                        DashboardTilePreferences.resetAll(context)
                        render(lastMetrics, lastActivity)
                    },
                    initialConfigs = configs,
                    onSaveConfigs = { savedConfigs ->
                        DashboardTilePreferences.save(context, pendingEntries, savedConfigs)
                        render(lastMetrics, lastActivity)
                    })
            }
        }, LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(8) })
    }

    private fun stepCard(steps: DashboardMetric, goal: DashboardMetric, config: Set<DashboardTileFeature>): View {
        val integers = NumberFormat.getIntegerInstance(context.displayLocale())
        val count = steps.value.toLongOrNull()?.takeIf { it >= 0 }
        val target = goal.value.toLongOrNull()?.takeIf { it > 0 }
        val progress = stepGoalProgress(steps, goal)
        val showScale = DashboardTileFeature.SCALE in config
        val showGoal = DashboardTileFeature.GOAL in config
        val showGoalProgress = DashboardTileFeature.GOAL_PROGRESS in config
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
            val initialSeries = freshCachedStepSeries()
            initialSeries?.let { stepBarsTarget?.invoke(it) }
            if (initialSeries == null || System.currentTimeMillis() - cachedStepAt > STEP_CACHE_MS) loadStepSeries()
            registerTileRefresh {
                val cached = freshCachedStepSeries()
                if (cached != null && (!seriesAppliedOnce || cached !== appliedSeries)) {
                    stepBarsTarget?.invoke(cached)
                }
                if (cached == null || System.currentTimeMillis() - cachedStepAt > STEP_CACHE_MS) loadStepSeries()
            }
            // Layout after design/step-tile-background-bars-mockup.svg: title row with a mint percent pill,
            // big number with a smaller unit, thin goal bar, goal line.
            val titleRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            titleRow.addView(header(metric), LayoutParams(0, -2, 1f))
            val percentText = progress?.takeIf { showScale }?.let {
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
            val reached = stepGoalStatus(steps, goal)?.takeIf { showGoalProgress }?.let { DomainText.tr(context, it) }
            val targetText = if (!showGoal) null else target?.let {
                context.getString(R.string.ov_step_target, targetSource, integers.format(it)) + (reached?.let { r -> " · $r" } ?: "")
            } ?: context.getString(R.string.ov_step_target_none)
            contentDescription = "${MetricText.title(context, metric.title)}. ${MetricText.value(context, metric.value)}." +
                (targetText?.let { " $it." } ?: "")
            baseDescription = contentDescription.toString()
            if (showScale && progress != null) {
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
            if (targetText != null) content.addView(label(targetText, 13f, muted), LayoutParams(-1, -2).apply { topMargin = dp(6) })
            content.addView(trendNote, LayoutParams(-1, -2).apply { topMargin = dp(4) })
            if (initialSeries != null) showSteps(initialSeries)
            attachInsights(this, metric, palette.indicator, config, DashboardMeasurement.STEPS, includeDayCourse = false)
        }
    }

    private var stepBarsTarget: ((StepIntervals.Series?) -> Unit)? = null

    private fun freshCachedStepSeries(): StepIntervals.Series? {
        val generation = DashboardTileStatisticsCache.currentGeneration()
        return cachedStepSeries?.takeIf { cachedStepGeneration == generation }
    }

    /** Reads today's step counter observations once (cached) and fills whichever step tile is on screen. */
    private fun loadStepSeries() {
        if (stepLoading) return
        stepLoading = true
        val token = ++stepLoadToken
        val generation = DashboardTileStatisticsCache.currentGeneration()
        val app = context.applicationContext
        Thread {
            val series = try {
                val zone = java.time.ZoneId.systemDefault()
                val now = java.time.Instant.now()
                val day = DashboardDay(java.time.LocalDate.now(zone), zone)
                val read = DashboardDayReader(app).read(DashboardMeasurement.STEPS, day, now)
                StepIntervals.compute(read.points, day)
            } catch (_: Exception) { null }
            if (token != stepLoadToken) return@Thread
            if (generation != DashboardTileStatisticsCache.currentGeneration()) {
                stepLoading = false
                return@Thread
            }
            cachedStepSeries = series
            cachedStepAt = System.currentTimeMillis()
            cachedStepGeneration = generation
            stepLoading = false
            post {
                if (isAttachedToWindow && token == stepLoadToken &&
                    generation == DashboardTileStatisticsCache.currentGeneration()) stepBarsTarget?.invoke(series)
            }
        }.start()
    }

    private fun pulseCard(metric: DashboardMetric, activity: StepActivityEstimate, config: Set<DashboardTileFeature>): MetricCard {
        val model = HeartRateGaugeModel.from(metric)
        val previous = lastPulse
        lastPulse = model
        val card = card(metric)
        card.content.addView(header(metric))
        val showScale = DashboardTileFeature.SCALE in config
        val gauge: HeartRateGaugeView? = if (showScale) HeartRateGaugeView(context).apply {
            show(model, activity)
            card.content.addView(this, LayoutParams(-1, -2))
        } else {
            // #1418 B5: SCALE is a real switch on the pulse tile; when disabled keep the mandatory value only.
            card.content.addView(label(MetricText.value(context, metric.value), 22f, palette.pulse, true).apply {
                tag = "metric_value"
            }, LayoutParams(-1, -2).apply { topMargin = dp(6) })
            null
        }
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
        attachInsights(card, metric.copy(title = DashboardMeasurement.PULSE.title), palette.pulse, config)
        if (gauge != null && previous?.bpm != null && model.bpm != null && previous.bpm != model.bpm) {
            gauge.post { if (gauge.isAttachedToWindow) gauge.show(model, activity, previous.fraction) }
        }
        return card
    }

    private fun nightOxygenCard(config: Set<DashboardTileFeature> = DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.NIGHT)): View {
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
            orientation = VERTICAL
        }
        val nightReason = label("", 10f, muted).apply { tag = "night_reason" }
        fun fill(night: NocturnalOxygen.Summary?) {
            insightRow.removeAllViews()
            nightReason.text = ""
            val selected = config.intersect(setOf(
                DashboardTileFeature.NIGHT_HOURS, DashboardTileFeature.NIGHT_COVERAGE,
                DashboardTileFeature.NIGHT_T90, DashboardTileFeature.NIGHT_ODI,
            ))
            if (night == null) {
                findViewWithTag<View>("night_status_icon")?.apply {
                    visibility = View.VISIBLE
                    contentDescription = context.getString(R.string.ov_night_loading_cd)
                }
                insightRow.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
                if (selected.isNotEmpty()) addIndicatorGrid(insightRow, listOf(
                    NightIndicatorCell(PlIcon.OXYGEN, "SpO₂", context.getString(R.string.ov_night_loading), palette.muted, null, "night_loading"),
                ))
                return
            }
            val nf = java.text.NumberFormat.getNumberInstance(context.displayLocale()).apply { maximumFractionDigits = 1 }
            val notComputable = context.getString(R.string.ov_not_computable)
            val cells = ArrayList<NightIndicatorCell>()
            if (DashboardTileFeature.NIGHT_HOURS in selected) cells += NightIndicatorCell(
                PlIcon.RECOVERY, context.getString(R.string.ov_night_hours),
                java.text.NumberFormat.getIntegerInstance(context.displayLocale()).format(night.samples), palette.muted,
                context.getString(R.string.ov_night_samples_cd, night.samples.toString()), "night_hours",
            )
            if (DashboardTileFeature.NIGHT_COVERAGE in selected) cells += NightIndicatorCell(
                PlIcon.HOURGLASS, context.getString(R.string.ov_night_coverage),
                night.coveragePercent?.let { "${nf.format(it)} %" } ?: notComputable, palette.muted, null, "night_coverage",
            )
            if (DashboardTileFeature.NIGHT_T90 in selected) cells += NightIndicatorCell(
                PlIcon.SIGNAL, "T90",
                if (!night.computable) notComputable else context.getString(R.string.ov_night_minutes, nf.format(night.minutesBelow90)),
                palette.muted, null, "night_t90",
            )
            if (DashboardTileFeature.NIGHT_ODI in selected) cells += NightIndicatorCell(
                PlIcon.BREATHING, "ODI3 / ODI4",
                if (!night.computable) notComputable
                else night.odi3?.let { context.getString(R.string.ov_night_odi_value, nf.format(it), nf.format(night.odi4)) } ?: notComputable,
                palette.muted, null, "night_odi",
            )
            insightRow.visibility = if (cells.isEmpty()) View.GONE else View.VISIBLE
            addIndicatorGrid(insightRow, cells)
            // The hourglass only belongs to the loading state.
            findViewWithTag<View>("night_status_icon")?.apply { visibility = View.GONE; contentDescription = null }
            nightReason.text = if (night.reason == "ok") "" else DomainText.nightReason(context, night.reason)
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
            val generation = DashboardTileStatisticsCache.currentGeneration()
            val fresh = cachedNight != null && cachedNightGeneration == generation
            apply(if (fresh) cachedNight else null)
            if (!fresh || System.currentTimeMillis() - cachedNightAt > NIGHT_CACHE_MS) loadNight()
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
    private fun hrvCard(config: Set<DashboardTileFeature> = DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.HRV)): View {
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
        val row = LinearLayout(context).apply { orientation = VERTICAL }
        val note = label("", 10f, muted).apply { tag = "dashboard_hrv_note" }
        fun hrvCurrent(): Boolean = hrvLoaded && cachedHrvGeneration == DashboardTileStatisticsCache.currentGeneration()
        fun fill(s: HrvBandSummary.Summary?) {
            row.removeAllViews()
            val selected = config.intersect(setOf(
                DashboardTileFeature.HRV_LAST_NIGHT, DashboardTileFeature.HRV_WEEKLY,
                DashboardTileFeature.HRV_BALANCED, DashboardTileFeature.HRV_STATUS,
            ))
            if (s == null) {
                note.text = context.getString(if (hrvCurrent()) R.string.ov_hrv_none else R.string.ov_night_loading)
                card.contentDescription = context.getString(R.string.ov_hrv_title) + ": " + note.text
                return
            }
            val nf = java.text.NumberFormat.getIntegerInstance(context.displayLocale())
            val dash = context.getString(R.string.ov_not_computable)
            fun ms(v: Double?) = v?.let { context.getString(R.string.ov_hrv_ms, nf.format(Math.round(it))) } ?: dash
            val cells = ArrayList<NightIndicatorCell>()
            if (DashboardTileFeature.HRV_LAST_NIGHT in selected) cells += NightIndicatorCell(
                PlIcon.NIGHT, context.getString(R.string.ov_hrv_last_night), ms(s.lastNightMs), palette.muted, null, "hrv_last_night",
            )
            if (DashboardTileFeature.HRV_WEEKLY in selected) cells += NightIndicatorCell(
                PlIcon.INFO_TREND, context.getString(R.string.ov_hrv_weekly), ms(s.weeklyMs), palette.muted, null, "hrv_weekly",
            )
            if (DashboardTileFeature.HRV_BALANCED in selected) cells += NightIndicatorCell(
                PlIcon.BASELINE, context.getString(R.string.ov_hrv_balanced),
                s.balancedRange?.let { (lo, hi) -> context.getString(R.string.ov_hrv_range, nf.format(Math.round(lo)), nf.format(Math.round(hi))) } ?: dash,
                palette.muted, null, "hrv_balanced",
            )
            if (DashboardTileFeature.HRV_STATUS in selected) cells += NightIndicatorCell(
                PlIcon.INFO_BAND, context.getString(R.string.ov_hrv_status), hrvStatusText(s), palette.muted, null, "hrv_status",
            )
            addIndicatorGrid(row, cells)
            row.visibility = if (cells.isEmpty()) View.GONE else View.VISIBLE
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
            val generation = DashboardTileStatisticsCache.currentGeneration()
            val fresh = hrvLoaded && cachedHrvGeneration == generation
            apply(if (fresh) cachedHrv else null)
            if (!fresh || System.currentTimeMillis() - cachedHrvAt > NIGHT_CACHE_MS) loadHrv()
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
        val token = ++hrvLoadToken
        val generation = DashboardTileStatisticsCache.currentGeneration()
        val app = context.applicationContext
        Thread {
            val summary = try { HrvBandSummary.read(app) } catch (_: Exception) { null }
            if (token != hrvLoadToken) return@Thread
            if (generation != DashboardTileStatisticsCache.currentGeneration()) {
                hrvLoaded = false
                hrvLoading = false
                return@Thread
            }
            cachedHrv = summary
            cachedHrvAt = System.currentTimeMillis()
            cachedHrvGeneration = generation
            hrvLoaded = true
            hrvLoading = false
            post {
                if (isAttachedToWindow && token == hrvLoadToken &&
                    generation == DashboardTileStatisticsCache.currentGeneration()) hrvFill?.invoke(summary)
            }
        }.start()
    }

    private var nightFill: ((NocturnalOxygen.Summary?) -> Unit)? = null

    private fun loadNight() {
        if (nightLoading) return
        nightLoading = true
        val token = ++nightLoadToken
        val generation = DashboardTileStatisticsCache.currentGeneration()
        val app = context.applicationContext
        Thread {
            val summary = try {
                val night = NightOxygenReader(app).read(java.time.Instant.now(), java.time.ZoneId.systemDefault())
                NocturnalOxygen.summarize(night.samples, night.start, night.end)
            } catch (_: Exception) { NocturnalOxygen.Summary(false, "Nachtserie nicht lesbar.", 0, null, null, null, null) }
            if (token != nightLoadToken) return@Thread
            if (generation != DashboardTileStatisticsCache.currentGeneration()) {
                nightLoading = false
                return@Thread
            }
            cachedNight = summary
            cachedNightAt = System.currentTimeMillis()
            cachedNightGeneration = generation
            nightLoading = false
            post {
                if (isAttachedToWindow && token == nightLoadToken &&
                    generation == DashboardTileStatisticsCache.currentGeneration()) nightFill?.invoke(summary)
            }
        }.start()
    }

    private companion object {
        /** Selected sleep night (first report time); kept across the overview's re-renders (#762). */
        @Volatile var selectedSleepNightMs: Long? = null
        /** #1029: the night whose further sleep details are open; null = all folded. Never carried to another night. */
        var sleepDetailsExpandedFor: Long? = null
        private const val SLEEP_CACHE_MS = 60_000L
        private const val LAYOUT_KEY = "layout_v1"
        const val STEP_CACHE_MS = 60_000L
        @Volatile var cachedStepSeries: StepIntervals.Series? = null
        @Volatile var cachedStepAt = 0L
        @Volatile var cachedStepGeneration = -1L
        const val NIGHT_CACHE_MS = 5 * 60_000L
        @Volatile var cachedNight: NocturnalOxygen.Summary? = null
        @Volatile var cachedNightAt = 0L
        @Volatile var cachedNightGeneration = -1L
        @Volatile var cachedHrv: HrvBandSummary.Summary? = null
        @Volatile var cachedHrvAt = 0L
        @Volatile var cachedHrvGeneration = -1L
        @Volatile var hrvLoaded = false

    }

    private data class NightIndicatorCell(
        val icon: PlIcon,
        val title: String,
        val value: String,
        val color: Int,
        val description: String?,
        val tagName: String,
    )

    /**
     * #1418 B4: indicators wrap by available width/font scale instead of squeezing four cells into one row, so titles
     * and values never break mid-word or overlap on 320 dp screens with 2× font. Default 360 dp uses a 2×2 grid.
     */
    private fun addIndicatorGrid(parent: LinearLayout, cells: List<NightIndicatorCell>) {
        if (cells.isEmpty()) return
        val config = resources.configuration
        val widthDp = if (config.screenWidthDp > 0) config.screenWidthDp.toFloat()
            else resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val columns = when {
            config.fontScale >= 1.5f || widthDp < 300f -> 1
            widthDp < 400f -> 2
            else -> 4
        }.coerceAtMost(cells.size)
        cells.chunked(columns).forEach { rowCells ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
            }
            rowCells.forEach { item ->
                val cell = LinearLayout(context).apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(4), dp(3), dp(4), dp(3))
                    contentDescription = item.description ?: "${item.title}: ${item.value}"
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    tag = "indicator_${item.tagName}"
                    addView(android.widget.ImageView(context).apply {
                        setImageDrawable(PlIcon.drawable(context, item.icon, 22, item.color))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LayoutParams(dp(22), dp(22)))
                    addView(label(item.title, 11f, muted, true).apply {
                        gravity = Gravity.CENTER
                        hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                    }, LayoutParams(-1, -2))
                    addView(label(item.value, 12f, ink).apply {
                        gravity = Gravity.CENTER
                        hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                    }, LayoutParams(-1, -2).apply { topMargin = dp(2) })
                }
                row.addView(cell, LayoutParams(0, -2, 1f))
            }
            repeat(columns - rowCells.size) {
                row.addView(View(context), LayoutParams(0, -2, 1f))
            }
            parent.addView(row, LayoutParams(-1, -2))
        }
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

    private fun metricCard(metric: DashboardMetric, accent: Int, config: Set<DashboardTileFeature> = emptySet()) = card(metric).apply {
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
        if (DashboardTileFeature.SCALE in config && profile != null && value != null) {
            content.addView(MetricReferenceScaleView(context, profile, value, accent, ink, muted,
                palette.track, palette.muted), LayoutParams(-1, dp(40)).apply { topMargin = dp(8) })
        }
        attachInsights(this, metric, accent, config)
    }

    /** Shared statistics/options renderer for every numeric tile; data is read off the UI thread and cached briefly. */
    private fun attachInsights(
        card: MetricCard,
        metric: DashboardMetric,
        accent: Int,
        config: Set<DashboardTileFeature> = emptySet(),
        measurementOverride: DashboardMeasurement? = null,
        includeDayCourse: Boolean = true,
    ) {
        val measurement = measurementOverride ?: DashboardMeasurement.entries.firstOrNull { it.title == metric.title } ?: return
        val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(measurement)) ?: return
        if (descriptor.kind != DashboardTileKind.GAUGE && descriptor.kind != DashboardTileKind.CUMULATIVE) return
        val requestedConfig = descriptor.sanitize(config)
        val box = LinearLayout(context).apply { orientation = VERTICAL; visibility = View.GONE; tag = "tile_insights_${metric.title}" }
        card.content.addView(box, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        var reservedHeight = 0
        var measuringPlaceholder = true
        box.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            // N4/N10: keep the largest observed placeholder height (e.g. when re-measured at a narrower test width)
            // so the final content can never reduce or exceed the reserved async geometry.
            if (measuringPlaceholder) reservedHeight = maxOf(reservedHeight, (bottom - top).coerceAtLeast(0))
        }
        val unit = if (measurement.unit.startsWith("Geräteskala")) "" else measurement.unit
        val cumulative = descriptor.kind == DashboardTileKind.CUMULATIVE
        fun number(value: Double): String = DashboardStatFormat.value(context, value, "")
        fun text(stat: DashboardStatValue): String = stat.value?.let { DashboardStatFormat.value(context, it, unit) }
            ?: context.getString(R.string.dash_unavailable)
        fun addLine(value: String, tagName: String, color: Int = muted, bold: Boolean = false) {
            box.addView(label(value, 11f, color, bold).apply { tag = tagName }, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        fun render(stats: DashboardTileStatistics) {
            measuringPlaceholder = false
            box.removeAllViews()
            box.minimumHeight = 0
            var any = false
            if (descriptor.kind == DashboardTileKind.GAUGE) {
                val selected = listOf(
                    DashboardTileFeature.TODAY_MIN to stats.todayMin,
                    DashboardTileFeature.TODAY_AVG to stats.todayAverage,
                    DashboardTileFeature.TODAY_MAX to stats.todayMax,
                ).filter { it.first in requestedConfig }
                if (selected.isNotEmpty()) {
                    // #1418 B4/B15: one full-width line per statistic instead of three squeezed columns. Long
                    // localized values ("Nicht verfügbar") therefore never overlap or run past the tile edge.
                    val row = LinearLayout(context).apply {
                        orientation = VERTICAL
                        tag = "tile_today_stats_${metric.title}"
                    }
                    row.addView(label(context.getString(R.string.dashboard_today_label), 11f, muted, true),
                        LayoutParams(-1, -2))
                    selected.forEach { (feature, stat) ->
                        val cell = LinearLayout(context).apply {
                            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                            tag = "tile_today_${feature.key}_${metric.title}"
                        }
                        val field = when (feature) {
                            DashboardTileFeature.TODAY_MIN -> R.string.dash_stat_min
                            DashboardTileFeature.TODAY_AVG -> R.string.dash_stat_avg
                            else -> R.string.dash_stat_max
                        }
                        cell.addView(label(context.getString(field), 10f, muted),
                            LayoutParams(-2, -2).apply { marginEnd = dp(6) })
                        cell.addView(label(text(stat), 11f, ink, true), LayoutParams(0, -2, 1f))
                        row.addView(cell, LayoutParams(-1, -2).apply { topMargin = dp(2) })
                    }
                    box.addView(row, LayoutParams(-1, -2))
                    any = true
                }
            }
            // The day course is mandatory and therefore never removed by configuration; it is always rendered
            // (empty track when no values) so the reserved async height never changes (N4).
            if (includeDayCourse) {
                box.addView(SparkView(context, accent, palette.track, unit).apply {
                    tag = "tile_day_course_${metric.title}"
                    show(stats.hourly, java.time.LocalTime.now().hour)
                }, LayoutParams(-1, dp(34)).apply { topMargin = dp(4) })
                any = true
            }
            fun periodLine(
                feature: DashboardTileFeature,
                stat: DashboardStatValue,
                window: String,
                field: String,
                daily: Boolean,
                period: DashboardPeriodStats,
            ) {
                if (feature !in requestedConfig) return
                val res = when {
                    daily && field == "min" && window == "7" -> R.string.dash_week_min_daily_value
                    daily && field == "avg" && window == "7" -> R.string.dash_week_avg_daily_value
                    daily && field == "max" && window == "7" -> R.string.dash_week_max_daily_value
                    daily && field == "min" && window == "30" -> R.string.dash_month_min_daily_value
                    daily && field == "avg" && window == "30" -> R.string.dash_month_avg_daily_value
                    daily && field == "max" && window == "30" -> R.string.dash_month_max_daily_value
                    field == "min" && window == "7" -> R.string.dash_week_min_value
                    field == "avg" && window == "7" -> R.string.dash_week_avg_value
                    field == "max" && window == "7" -> R.string.dash_week_max_value
                    field == "min" -> R.string.dash_month_min_value
                    field == "avg" -> R.string.dash_month_avg_value
                    else -> R.string.dash_month_max_value
                }
                val base = context.getString(res, text(stat))
                val line = when {
                    stat.available && period.singleSampleDays > 0 -> base + context.getString(
                        R.string.dash_period_days_suffix_single,
                        period.validDays, period.windowDays, period.singleSampleDays,
                    )
                    stat.available && period.validDays < period.windowDays ->
                        base + context.getString(R.string.dash_period_days_suffix, period.validDays, period.windowDays)
                    else -> base
                }
                addLine(line, "tile_${feature.key}_${metric.title}")
                any = true
            }
            periodLine(DashboardTileFeature.WEEK_MIN, stats.week.min, "7", "min", cumulative, stats.week)
            periodLine(DashboardTileFeature.WEEK_AVG, stats.week.average, "7", "avg", cumulative, stats.week)
            periodLine(DashboardTileFeature.WEEK_MAX, stats.week.max, "7", "max", cumulative, stats.week)
            periodLine(DashboardTileFeature.MONTH_MIN, stats.month.min, "30", "min", cumulative, stats.month)
            periodLine(DashboardTileFeature.MONTH_AVG, stats.month.average, "30", "avg", cumulative, stats.month)
            periodLine(DashboardTileFeature.MONTH_MAX, stats.month.max, "30", "max", cumulative, stats.month)

            if (DashboardTileFeature.PREVIOUS_PERIOD in requestedConfig) {
                val prev = stats.previousPeriod.previousAverage
                addLine(
                    if (prev.available) context.getString(R.string.dash_previous_period_value, text(prev))
                    else context.getString(R.string.dash_previous_period_missing),
                    "tile_previous_period_${metric.title}",
                )
                any = true
            }
            if (DashboardTileFeature.TREND in requestedConfig) {
                val delta = stats.previousPeriod.delta
                val trend = stats.previousPeriod.trend
                val line = if (delta.available && trend != null) {
                    val deltaText = (if (delta.value!! > 0) "+" else "") + text(delta)
                    context.getString(when (trend) {
                        DashboardTrend.UP -> R.string.dash_trend_up
                        DashboardTrend.DOWN -> R.string.dash_trend_down
                        DashboardTrend.STABLE -> R.string.dash_trend_stable
                    }, deltaText)
                } else context.getString(R.string.dash_trend_unavailable)
                addLine(line, "tile_trend_${metric.title}")
                any = true
            }
            if (DashboardTileFeature.LAST_UPDATED in requestedConfig) {
                val at = stats.lastUpdated
                val line = if (at == null) context.getString(R.string.dash_last_updated_missing)
                else {
                    val pattern = android.text.format.DateFormat.getBestDateTimePattern(context.displayLocale(), "yMdHm")
                    val fmt = java.time.format.DateTimeFormatter.ofPattern(pattern, context.displayLocale()).withZone(ZoneId.systemDefault())
                    context.getString(R.string.dash_last_updated_value, fmt.format(at))
                }
                addLine(line, "tile_last_updated_${metric.title}")
                any = true
            }
            if (DashboardTileFeature.VALUE_COUNT in requestedConfig) {
                addLine(context.getString(R.string.dash_value_count_value, stats.todayCount), "tile_value_count_${metric.title}")
                any = true
            }
            if (DashboardTileFeature.COVERAGE in requestedConfig) {
                val coverage = stats.coveragePercent
                val line = if (coverage != null) {
                    context.getString(R.string.dash_coverage_value, NumberFormat.getNumberInstance(context.displayLocale()).apply {
                        minimumFractionDigits = 0; maximumFractionDigits = 0
                    }.format(coverage))
                } else context.getString(R.string.dash_coverage_unavailable)
                addLine(line, "tile_coverage_${metric.title}")
                // B7: period coverage (days with data / window days) is visible, never implied by a bare average.
                addLine(
                    context.getString(
                        R.string.dash_period_coverage_value,
                        stats.week.validDays, stats.week.windowDays,
                        stats.month.validDays, stats.month.windowDays,
                    ),
                    "tile_period_coverage_${metric.title}",
                )
                // B7: single-measurement days are named explicitly; they still count as days with data, but are
                // never presented as complete-day coverage.
                addLine(
                    context.getString(
                        R.string.dash_period_coverage_single_value,
                        stats.week.singleSampleDays, stats.month.singleSampleDays,
                    ),
                    "tile_period_single_${metric.title}",
                )
                any = true
            }
            if (DashboardTileFeature.SOURCES in requestedConfig) {
                val note = stats.sourcesNote?.takeIf { it.isNotBlank() } ?: context.getString(R.string.dash_unavailable)
                addLine(sourcesLine(note), "tile_sources_${metric.title}")
                any = true
            }
            if (DashboardTileFeature.WEEK_SAME_TIME in requestedConfig) {
                val week = stats.weekSameTimeAverage
                val delta = stats.weekSameTimeDelta
                val deltaText = delta?.let { d ->
                    "  ${if (d > 0.05) "▲" else if (d < -0.05) "▼" else "●"} ${if (d > 0) "+" else ""}${number(d)}"
                } ?: ""
                val weekText = if (week == null) context.getString(R.string.ov_week_pending, stats.weekSameTimeDays, TileInsightCalc.MIN_WEEK_DAYS)
                    else context.getString(R.string.ov_week_now, DashboardStatFormat.value(context, week, unit)) + deltaText
                addLine(weekText, "tile_week_same_time_${metric.title}", if (week == null) muted else ink, week != null)
                any = true
            }
            if (DashboardTileFeature.BAND_HISTORY in requestedConfig) {
                // N4/N10: configured option rows are always rendered with deterministic height; absent band data is
                // a labelled explicit unavailable line plus an empty spark track instead of a late layout jump.
                val fit = stats.fit
                val fitText = if (fit == null) optionalUnavailable(context, DashboardTileFeature.BAND_HISTORY) else {
                    val dayLabel = if (fit.date == java.time.LocalDate.now()) context.getString(R.string.ov_today_word)
                        else fit.date.format(java.time.format.DateTimeFormatter.ofPattern(context.shortDatePattern(false), context.displayLocale()))
                    context.getString(R.string.ov_band_history, dayLabel, number(fit.average), number(fit.min), number(fit.max), unit, valuesText(fit.count))
                }
                box.addView(label(fitText, 11f, muted).apply { tag = "tile_fit_${metric.title}" },
                    LayoutParams(-1, -2).apply { topMargin = dp(8) })
                box.addView(SparkView(context, accent, palette.track, unit).apply {
                    alpha = 0.7f; tag = "tile_fit_spark_${metric.title}"
                    show(fit?.hourly ?: List(24) { null }, java.time.LocalTime.now().hour)
                }, LayoutParams(-1, dp(34)).apply { topMargin = dp(4) })
                any = true
            }
            if (DashboardTileFeature.BAND_DAY_TOTAL in requestedConfig) {
                val d = stats.bandDay
                val line = if (d == null) optionalUnavailable(context, DashboardTileFeature.BAND_DAY_TOTAL) else {
                    val at = stats.bandDayLatestMs?.let {
                        java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(it))
                    } ?: "–"
                    context.getString(R.string.ov_band_active_kcal, number(d.total), at)
                }
                box.addView(label(line, 11f, muted).apply {
                    tag = "tile_band_day_${metric.title}"
                }, LayoutParams(-1, -2).apply { topMargin = dp(8) })
                any = true
            }
            if (DashboardTileFeature.SPO2_BANDS in requestedConfig) {
                val bands = stats.spo2Bands
                box.addView(object : View(context) {
                    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
                    private val r = android.graphics.RectF()
                    override fun onDraw(c: Canvas) {
                        val w = width.toFloat()
                        if (bands == null) {
                            p.color = palette.track; r.set(0f, 0f, w, height.toFloat())
                            c.drawRoundRect(r, height / 2f, height / 2f, p); return
                        }
                        val (hi, mid, lo) = bands
                        var x = 0f
                        listOf(hi to palette.indicator, mid to palette.oxygen, lo to Color.rgb(205, 57, 65)).forEach { (share, col) ->
                            if (share <= 0.0) return@forEach
                            val seg = (share / 100.0).toFloat() * w
                            p.color = col; p.alpha = 200; r.set(x, 0f, x + seg, height.toFloat())
                            c.drawRoundRect(r, height / 2f, height / 2f, p); x += seg
                        }
                    }
                }.apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    tag = "tile_spo2_bands_${metric.title}"
                }, LayoutParams(-1, dp(7)).apply { topMargin = dp(8) })
                val labelText = if (bands == null) optionalUnavailable(context, DashboardTileFeature.SPO2_BANDS)
                    else context.getString(R.string.ov_spo2_bands, bands.first.toInt(), bands.second.toInt(), bands.third.toInt())
                box.addView(label(labelText, 10f, muted),
                    LayoutParams(-1, -2).apply { topMargin = dp(3) })
                any = true
            }
            if (any) {
                // N4/N10: keep the measured placeholder height as a floor for EVERY final state (populated or
                // unavailable), so neither asynchronous growth nor shrinking changes tile/scroll geometry.
                if (reservedHeight > 0) box.minimumHeight = reservedHeight
                box.visibility = View.VISIBLE
            } else {
                box.visibility = View.GONE
            }
        }
        // N3: a failed/empty batch renders an explicit unavailable state instead of staying INVISIBLE with reserved
        // blank rows. Reusing render() keeps the configured layout height with every row saying "Nicht verfügbar".
        // A thrown read is a read error; a missing result row is "no data available" for this tile.
        fun renderUnavailable(failed: Boolean) {
            render(DashboardTileStatistics(tileId = descriptor.id, kind = descriptor.kind))
            if (box.visibility != View.VISIBLE) {
                box.removeAllViews()
                box.visibility = View.VISIBLE
            }
            // N12: minimal configurations may only render the mandatory day-course sparkline; a missing result
            // must always carry a visible text state, never only an accessibility contentDescription.
            fun hasVisibleText(view: View): Boolean {
                if (view.visibility != View.VISIBLE) return false
                if (view is TextView && view.text.isNotBlank()) return true
                if (view is android.view.ViewGroup) {
                    for (i in 0 until view.childCount) if (hasVisibleText(view.getChildAt(i))) return true
                }
                return false
            }
            if (!hasVisibleText(box)) {
                addLine(context.getString(R.string.dash_unavailable), "tile_unavailable_${metric.title}")
            }
            if (failed) {
                val message = context.getString(R.string.dash_read_error_arg, context.getString(R.string.dash_unavailable))
                box.addView(label(message, 11f, muted).apply { tag = "tile_read_error_${metric.title}" },
                    LayoutParams(-1, -2).apply { topMargin = dp(4) })
                box.contentDescription = message
            } else {
                box.contentDescription = context.getString(R.string.dash_unavailable)
            }
        }
        var lastRenderedStats: DashboardTileStatistics? = null
        val receivedAt = metric.receivedAt
        fun computeCacheKey(): String = dashboardTileCacheKey(
            context, descriptor.id, java.time.LocalDate.now(), receivedAt, requestedConfig, stepGoal,
        )
        var cacheKey = computeCacheKey()
        var item = DashboardTileBatchItem(cacheKey, descriptor, measurement, metric, requestedConfig)
        fun newPending(): PendingTile = PendingTile(
            cacheKey,
            item,
            box,
            { stats -> lastRenderedStats = stats; render(stats) },
            { failed -> lastRenderedStats = null; renderUnavailable(failed) },
        )
        var pending = newPending()
        fun fetchSingleTile(entry: PendingTile) {
            // Defensive single-item path if a card is ever built outside render().
            val entryItem = entry.item
            val token = synchronized(this@DashboardOverviewView) { ++batchGeneration }
            val requestSequence = DashboardTileStatisticsCache.nextRequestSequence()
            val app = context.applicationContext
            val port = tileBatchReadPort ?: DatabaseDashboardTileBatchReadPort(app)
            Thread {
                val zone = ZoneId.systemDefault()
                val now = Instant.now()
                var failed = false
                val stats = try { port.read(listOf(entryItem), now, zone, stepGoal) } catch (_: Exception) {
                    failed = true
                    emptyList()
                }.firstOrNull { it.key == entryItem.key }?.stats
                var accepted = false
                synchronized(this@DashboardOverviewView) {
                    if (token == batchGeneration) {
                        if (stats != null) DashboardTileStatisticsCache.put(entry.cacheKey, stats, requestSequence)
                        accepted = true
                    }
                }
                if (!accepted) return@Thread
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (token != batchGeneration || !canDeliver(entry.target)) return@post
                    if (stats != null) entry.render(stats) else entry.renderUnavailable(failed)
                }
            }.start()
        }
        fun refreshTile() {
            val freshKey = computeCacheKey()
            if (freshKey != cacheKey) {
                cacheKey = freshKey
                item = DashboardTileBatchItem(cacheKey, descriptor, measurement, metric, requestedConfig)
                pending = newPending()
                lastRenderedStats = null
            }
            val cached = DashboardTileStatisticsCache.get(cacheKey)
            if (cached != null) {
                if (lastRenderedStats !== cached) {
                    lastRenderedStats = cached
                    render(cached)
                }
                return
            }
            val batch = currentBatch
            if (batch != null) batch += pending else fetchSingleTile(pending)
        }
        registerTileRefresh { refreshTile() }
        val cached = DashboardTileStatisticsCache.get(cacheKey)
        if (cached != null) {
            lastRenderedStats = cached
            render(cached)
            return
        }
        // Reserve the known static line geometry while the batch read runs. Without this the dashboard
        // changes scroll height asynchronously when the first stats arrive (visible as layout jump).
        fun placeholderLine(text: String = " ") {
            box.addView(label(text, 11f, muted), LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        run {
            var reserved = false
            // Worst-case representative value width: includes localized decimal digits and the unit, so populated
            // labels (e.g. "Atemzüge/min" in a half-width tile) never wrap more lines than the reserved rows (N10).
            val placeholderNumber = NumberFormat.getNumberInstance(context.displayLocale()).apply {
                minimumFractionDigits = 1
                maximumFractionDigits = 1
            }.format(12345.6)
            val placeholderValue = if (unit.isBlank()) placeholderNumber else "$placeholderNumber $unit"
            if (descriptor.kind == DashboardTileKind.GAUGE) {
                val selected = listOf(
                    DashboardTileFeature.TODAY_MIN to DashboardTileFeature.TODAY_MIN,
                    DashboardTileFeature.TODAY_AVG to DashboardTileFeature.TODAY_AVG,
                    DashboardTileFeature.TODAY_MAX to DashboardTileFeature.TODAY_MAX,
                ).filter { it.first in requestedConfig }
                if (selected.isNotEmpty()) {
                    val row = LinearLayout(context).apply { orientation = VERTICAL }
                    row.addView(label(" ", 11f, muted, true), LayoutParams(-1, -2))
                    selected.forEach {
                        val cell = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                        cell.addView(label(" ", 10f, muted), LayoutParams(-2, -2).apply { marginEnd = dp(6) })
                        cell.addView(label(" ", 11f, ink, true), LayoutParams(0, -2, 1f))
                        row.addView(cell, LayoutParams(-1, -2).apply { topMargin = dp(2) })
                    }
                    box.addView(row, LayoutParams(-1, -2))
                    reserved = true
                }
            }
            fun periodPlaceholder(feature: DashboardTileFeature): String {
                val res = when {
                    cumulative && feature == DashboardTileFeature.WEEK_MIN -> R.string.dash_week_min_daily_value
                    cumulative && feature == DashboardTileFeature.WEEK_AVG -> R.string.dash_week_avg_daily_value
                    cumulative && feature == DashboardTileFeature.WEEK_MAX -> R.string.dash_week_max_daily_value
                    cumulative && feature == DashboardTileFeature.MONTH_MIN -> R.string.dash_month_min_daily_value
                    cumulative && feature == DashboardTileFeature.MONTH_AVG -> R.string.dash_month_avg_daily_value
                    cumulative && feature == DashboardTileFeature.MONTH_MAX -> R.string.dash_month_max_daily_value
                    feature == DashboardTileFeature.WEEK_MIN -> R.string.dash_week_min_value
                    feature == DashboardTileFeature.WEEK_AVG -> R.string.dash_week_avg_value
                    feature == DashboardTileFeature.WEEK_MAX -> R.string.dash_week_max_value
                    feature == DashboardTileFeature.MONTH_MIN -> R.string.dash_month_min_value
                    feature == DashboardTileFeature.MONTH_AVG -> R.string.dash_month_avg_value
                    else -> R.string.dash_month_max_value
                }
                return context.getString(res, placeholderValue) +
                    context.getString(R.string.dash_period_days_suffix_single, 30, 30, 88)
            }
            for (feature in listOf(
                DashboardTileFeature.WEEK_MIN, DashboardTileFeature.WEEK_AVG, DashboardTileFeature.WEEK_MAX,
                DashboardTileFeature.MONTH_MIN, DashboardTileFeature.MONTH_AVG, DashboardTileFeature.MONTH_MAX,
            )) {
                if (feature in requestedConfig) { placeholderLine(periodPlaceholder(feature)); reserved = true }
            }
            if (DashboardTileFeature.PREVIOUS_PERIOD in requestedConfig) {
                placeholderLine(context.getString(R.string.dash_previous_period_value, placeholderValue)); reserved = true
            }
            if (DashboardTileFeature.TREND in requestedConfig) {
                val trendValue = "+$placeholderValue"
                val trendPlaceholder = listOf(
                    R.string.dash_trend_up, R.string.dash_trend_down, R.string.dash_trend_stable,
                ).map { context.getString(it, trendValue) }.maxByOrNull { it.length } ?: trendValue
                placeholderLine(trendPlaceholder); reserved = true
            }
            if (DashboardTileFeature.LAST_UPDATED in requestedConfig) {
                placeholderLine(context.getString(R.string.dash_last_updated_value, "00.00.0000, 00:00")); reserved = true
            }
            if (DashboardTileFeature.VALUE_COUNT in requestedConfig) {
                placeholderLine(context.getString(R.string.dash_value_count_value, 888888)); reserved = true
            }
            if (DashboardTileFeature.COVERAGE in requestedConfig) {
                placeholderLine(context.getString(R.string.dash_coverage_unavailable))
                placeholderLine(context.getString(R.string.dash_period_coverage_value, 88, 88, 88, 88))
                placeholderLine(context.getString(R.string.dash_period_coverage_single_value, 88, 88))
                reserved = true
            }
            if (DashboardTileFeature.SOURCES in requestedConfig) {
                placeholderLine(sourcesLine(metric.note.takeIf { it.isNotBlank() } ?: context.getString(R.string.dash_unavailable)))
                reserved = true
            }
            if (DashboardTileFeature.WEEK_SAME_TIME in requestedConfig) {
                placeholderLine(context.getString(R.string.ov_week_now, placeholderValue) + "  ▲ +$placeholderNumber")
                reserved = true
            }
            // N4: reserve dynamic option rows with the same geometry as their final render so real FIT/hourly data
            // cannot grow the card after the background batch completes.
            if (includeDayCourse) {
                box.addView(View(context), LayoutParams(-1, dp(34)).apply { topMargin = dp(4) })
                reserved = true
            }
            if (DashboardTileFeature.BAND_HISTORY in requestedConfig && BandSeries.of(measurement) != null) {
                // Representative text (same resources/format, worst-case digits and unit) so wrapped label height
                // covers both populated and unavailable final rows (N4/N10).
                val sampleDate = java.time.LocalDate.now().minusDays(1).format(
                    java.time.format.DateTimeFormatter.ofPattern(context.shortDatePattern(false), context.displayLocale())
                )
                val populated = context.getString(
                    R.string.ov_band_history, sampleDate, placeholderNumber, placeholderNumber, placeholderNumber,
                    unit, valuesText(100),
                )
                val placeholder = listOf(
                    populated, optionalUnavailable(context, DashboardTileFeature.BAND_HISTORY),
                ).maxByOrNull { it.length } ?: populated
                box.addView(label(placeholder, 11f, muted), LayoutParams(-1, -2).apply { topMargin = dp(8) })
                box.addView(View(context), LayoutParams(-1, dp(34)).apply { topMargin = dp(4) })
                reserved = true
            }
            if (DashboardTileFeature.BAND_DAY_TOTAL in requestedConfig && measurement == DashboardMeasurement.CALORIES_ACTIVE) {
                val populated = context.getString(R.string.ov_band_active_kcal, placeholderNumber, "00:00")
                val placeholder = listOf(
                    populated, optionalUnavailable(context, DashboardTileFeature.BAND_DAY_TOTAL),
                ).maxByOrNull { it.length } ?: populated
                box.addView(label(placeholder, 11f, muted), LayoutParams(-1, -2).apply { topMargin = dp(8) })
                reserved = true
            }
            if (DashboardTileFeature.SPO2_BANDS in requestedConfig && measurement == DashboardMeasurement.OXYGEN) {
                val populated = context.getString(R.string.ov_spo2_bands, 100, 100, 100)
                val placeholder = listOf(
                    populated, optionalUnavailable(context, DashboardTileFeature.SPO2_BANDS),
                ).maxByOrNull { it.length } ?: populated
                box.addView(View(context), LayoutParams(-1, dp(7)).apply { topMargin = dp(8) })
                box.addView(label(placeholder, 10f, muted), LayoutParams(-1, -2).apply { topMargin = dp(3) })
                reserved = true
            }
            if (reserved) box.visibility = View.INVISIBLE
        }
        val batch = currentBatch
        if (batch != null) batch += pending else fetchSingleTile(pending)
    }

    /** B12: exactly one localized source prefix even though stored notes may already start with one. */
    private fun sourcesLine(note: String): String {
        val cleaned = note.trim().replace(
            Regex("^(Quelle|Source|Fuente|Origine)\\s*:\\s*", RegexOption.IGNORE_CASE), "",
        )
        return context.getString(R.string.dash_sources_value, cleaned)
    }

    private fun valuesText(count: Int) = context.getString(if (count == 1) R.string.ov_values_one else R.string.ov_values_many, count)

    private fun card(metric: DashboardMetric) = MetricCard(metric)

    /** Sleep tile plus the band's sleep stages of the last 24 h (#329, owner 26.11.2026: events only, no duration). */
    private fun sleepCard(
        metric: DashboardMetric,
        config: Set<DashboardTileFeature> = DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.SLEEP),
    ) = metricCard(metric, violet).apply {
        val box = LinearLayout(context).apply { orientation = VERTICAL; visibility = View.GONE; tag = "sleep_band_stages" }
        content.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val app = context.applicationContext
        var appliedOnce = false
        var appliedNights: List<SleepStages.Night>? = null
        var appliedAssessments: List<BandSleepAssessment.Night>? = null
        var appliedNightStats: Map<Long, NightStatsCore.Stats>? = null
        fun resetStagesView() {
            box.removeAllViews()
            content.findViewWithTag<TextView>("metric_value")?.text = MetricText.value(context, metric.value)
            setCustomClick(null)
        }
        fun fill(nights: List<SleepStages.Night>) {
            if (nights.isEmpty()) {
                val selected = MeasurementDeviceSelectionStore.selectedDeviceId(context)
                resetStagesView()
                if (selected != null) {
                    box.addView(label(context.getString(R.string.sleep_device_no_stages, selected), 12f, muted).apply {
                        tag = "sleep_device_no_stages"
                    })
                    box.visibility = View.VISIBLE
                } else box.visibility = View.GONE
                return
            }
            box.findViewWithTag<View>("sleep_device_no_stages")?.let { box.removeAllViews() }
            // #762: the headline must not say "no data" while band stages are shown below (no duration is claimed)
            val onlyBand = nights.all { night -> night.events.all { it.origin == ProjectionOrigin.BAND_FIT } }
            content.findViewWithTag<TextView>("metric_value")?.text =
                context.getString(if (onlyBand) R.string.sleep_band_value else R.string.sleep_stages_value)
            // the selected night survives the frequent re-renders of the overview
            var index = nights.indexOfFirst { it.firstMs == selectedSleepNightMs }.takeIf { it >= 0 } ?: nights.lastIndex
            fun show() { selectedSleepNightMs = nights[index].firstMs; renderNight(box, nights, index, config) { index = it; show() } }
            show()
            // #762: tapping the sleep tile picks a night by date (the generic day dialog has no sleep data)
            val zone = ZoneId.systemDefault()
            setCustomClick {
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
        fun apply(snapshot: SleepCardCache.Snapshot) {
            val cached = snapshot.nights
            if (cached == null) {
                appliedOnce = false
                appliedNights = null
                appliedAssessments = null
                appliedNightStats = null
                box.visibility = View.GONE
                resetStagesView()
                return
            }
            val nights = cached.first
            if (appliedOnce && nights == appliedNights && snapshot.assessments == appliedAssessments &&
                snapshot.nightStats == appliedNightStats) return
            appliedOnce = true
            appliedNights = nights
            appliedAssessments = snapshot.assessments
            appliedNightStats = snapshot.nightStats
            fill(nights)
        }
        fun applyAndMaybeLoad() {
            val snapshot = SleepCardCache.snapshot()
            val cached = snapshot.nights
            apply(snapshot)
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
                            if (changed == true) post {
                                if (isAttachedToWindow && token == sleepLoadToken && SleepCardCache.snapshot().version == expectedVersion) {
                                    sleepFill?.invoke()
                                }
                            }
                        }
                    }.start()
                }
            }
        }
        // #737 flicker: the overview re-renders every 5 s; reading the nights each time hid the card for a moment.
        // Show the last known nights at once; re-read them in the background at most once a minute.
        sleepFill = { applyAndMaybeLoad() }
        registerTileRefresh { applyAndMaybeLoad() }
        applyAndMaybeLoad()
    }

    /** One night of band sleep stages with navigation to the neighbouring nights (#762). */
    private fun renderNight(
        box: LinearLayout,
        nights: List<SleepStages.Night>,
        index: Int,
        config: Set<DashboardTileFeature>,
        select: (Int) -> Unit,
    ) {
        box.removeAllViews()
        val showStages = DashboardTileFeature.SLEEP_STAGES in config
        val showAssessment = DashboardTileFeature.SLEEP_ASSESSMENT in config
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
        val durations = SleepStages.durationsMs(night)
        val hasStages = durations.isNotEmpty()
        if (showStages) {
            box.addView(label(context.getString(R.string.sleep_band_summary, night.events.size,
                time.format(Instant.ofEpochMilli(night.firstMs!!)), time.format(Instant.ofEpochMilli(night.lastMs!!))), 12f, muted))
            box.addView(SleepStageStripView(context, night, palette.track).apply {
                tag = "sleep_band_strip"
                contentDescription = context.getString(R.string.sleep_band_cd, c[1] ?: 0, c[2] ?: 0, c[3] ?: 0, c[4] ?: 0, c[0] ?: 0)
            }, LinearLayout.LayoutParams(-1, dp(88)).apply { topMargin = dp(4) })
            // legend uses exactly the chart's colours and order
            // #1016: two rows of two, each stage followed by its summed duration, so narrow screens never cut text
            val legend = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; tag = "sleep_band_legend" }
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
        }
        // #1029: score and quality stay visible; everything below is folded and opened per night
        val details = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; tag = "sleep_details" }
        val sleepCache = SleepCardCache.snapshot()
        // Band-only assessment/scores are never shown for generic or unknown-origin sleep data.
        if (showAssessment && bandOnly) BandSleepAssessment.forNight(sleepCache.assessments, night.firstMs, night.lastMs)?.let {
            renderAssessment(box, details, it, time, locale, sleepCache)
        }
        if (showStages) {
            details.addView(label(context.getString(R.string.sleep_band_legend, c[1] ?: 0, c[2] ?: 0, c[3] ?: 0, c[4] ?: 0, c[0] ?: 0), 11f, muted)
                .apply { tag = "sleep_band_changes" }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            details.addView(label(context.getString(if (bandOnly) R.string.sleep_band_note else R.string.sleep_generic_note),
                11f, muted).apply { tag = "sleep_band_note" })
        }
        if (showStages || showAssessment) {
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
                    renderNight(box, nights, index, config, select)
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            box.addView(details, LinearLayout.LayoutParams(-1, -2))
        }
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

    private inner class MetricCard(private val metric: DashboardMetric) : android.widget.FrameLayout(context) {
        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP), dp(DesignTokens.SUB_PAD_DP))
        }
        private var customClick: (() -> Unit)? = null

        internal fun setCustomClick(handler: (() -> Unit)?) {
            customClick = handler
            bindOpenDay()
        }

        /** Keeps the day-navigation hook current on reused cards without overriding tile-specific clicks. */
        internal fun bindOpenDay() {
            val custom = customClick
            val show = openDay
            if (custom != null) {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                isFocusable = true
                setOnClickListener { custom() }
            } else if (show != null && metric.title != "Ground Rules") {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                isFocusable = true
                setOnClickListener { show(metric.title) }
            } else {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                isFocusable = false
                setOnClickListener(null)
            }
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
            bindOpenDay()
            addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
            val indicator = ReceptionIndicatorView(context, metric, stepGoal).apply {
                tag = "reception_indicator_${metric.title}"
            }
            addView(indicator, android.widget.FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(4)
                marginEnd = dp(4)
            })
            registerTileRefresh { bindOpenDay() }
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

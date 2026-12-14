package de.pulselibre.activities

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import de.pulselibre.AppPalette
import de.pulselibre.ActivityDataDeletion
import de.pulselibre.CirqaDatabase
import de.pulselibre.FoldTiles
import de.pulselibre.DesignTokens
import de.pulselibre.FitHistoricalObservations
import de.pulselibre.R
import de.pulselibre.UnifiedMeasurements
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import de.pulselibre.positiontracking.PositionTrackSummary
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Main tab "Aktivitäten" (#792): every band activity and phone track, newest first, all collapsed. Opening one shows
 * its values and the offline track view. The activity type can be set by the user and is kept separately from the data.
 */
class ActivitiesView(context: Context) : LinearLayout(context) {
    private val palette = AppPalette.of(context)
    private val main = Handler(Looper.getMainLooper())
    private val list = LinearLayout(context).apply { orientation = VERTICAL }
    private val foldPrefs = context.getSharedPreferences("activity_groups", Context.MODE_PRIVATE)
    private val maps = mutableMapOf<String, MapTrackView>()
    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    /** #809: both profiles are computed here, on the loading thread; null = quality too low, section hidden. */
    private data class Loaded(val entry: ActivityEntry, val points: List<PositionPoint>, val suggestion: ActivityType?,
        val pace: ActivityProfiles.Pace? = null, val elevation: ActivityProfiles.Elevation? = null,
        val heart: List<ActivityMultiProfile.Point> = emptyList(), val oxygen: List<ActivityMultiProfile.Point> = emptyList())

    init {
        orientation = VERTICAL; tag = "activities_view"
        addView(TextView(context).apply { text = context.getString(R.string.act_title); DesignTokens.heading(this, DesignTokens.TAB_TITLE_SP, palette.ink) })
        addView(TextView(context).apply {
            text = context.getString(R.string.act_intro); textSize = DesignTokens.DESCRIPTION_SP; setTextColor(palette.muted); setPadding(0, dp(4), 0, dp(8))
        })
        addView(list)
    }

    /** #803/12: results of an older refresh, or one finished after the tab was left, are dropped (no late map). */
    private var generation = 0

    /** Activities whose deletion is still running; deletion can wait minutes on a busy database (S10, 05.12.). */
    private val deleting = mutableSetOf<String>()

    /** Reads in the background; the tab never blocks on the database. */
    fun refresh() {
        val gen = ++generation
        if (list.childCount == 0) showLoadingRow()
        Thread {
            // Like the history reader: wait out a busy database (restore rebuild, maintenance, another deletion).
            val loaded = try { Result.success(de.pulselibre.CirqaSqliteBusyRetry.runPatiently { load() }) }
                catch (e: Exception) { Result.failure(e) }
            main.post {
                if (gen != generation || !isShown) return@post
                loaded.fold({ render(it) }, { renderLoadError(it) })
            }
        }.start()
    }

    private fun load(): List<Loaded> {
        val sessions = CirqaDatabase(context).use { db ->
            // Reading must not depend on writing: a long writer (rebuild/maintenance after an update) kept the list
            // failing for ~20 min on the S10 (05.12.). WAL readers still see the last committed state.
            refreshBestEffort { UnifiedMeasurements(db.writableDatabase).refresh() }
            readBandSessions(db.readableDatabase)
        }
        PositionTrackStore(context).use { store ->
            val tracks = store.sessions()
            return ActivityCatalog.merge(sessions, tracks, System.currentTimeMillis())
                .filterNot { ActivityHiddenStore.isHidden(context, it.key) }.map { e ->
                val pts = e.track?.let { store.points(it.id) }.orEmpty()
                Loaded(e, pts, ActivityTypeSuggestion.suggest(pts), ActivityProfiles.pace(pts), ActivityProfiles.elevation(pts),
                    readMetric(e, "bpm", "heart_rate", 30.0, 240.0), readMetric(e, "spo2_percent", "spo2", 1.0, 100.0, oxygen = true))
            }
        }
    }

    /** Read activity records and, for oxygen only, actual time-stamped SpO₂ samples during the same device's session. */
    private fun readMetric(e: ActivityEntry, primary: String, alternate: String, min: Double, max: Double, oxygen: Boolean = false): List<ActivityMultiProfile.Point> {
        // A phone-only track must not claim coincident band samples from an unrelated session.
        if (e.band == null) return emptyList()
        val end = e.band.endMs
        if (end <= e.startMs) return emptyList()
        return try {
            CirqaDatabase(context).use { helper ->
                readProfileMetric(helper.readableDatabase, e.startMs, end, primary, alternate, min, max, oxygen)
            }
        } catch (_: android.database.sqlite.SQLiteException) { emptyList() }
    }

    /**
     * A failed read is never shown as "no activities": that looked like every activity had been deleted (S10, 05.12.).
     * The error names its type and the app frame it came from (no measurement values), with a retry.
     */
    /** First load on a large database takes seconds (S25, 12.12.); show progress instead of an empty list. */
    private fun showLoadingRow() {
        list.addView(LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; tag = "activities_loading"
            setPadding(0, dp(12), 0, dp(12))
            addView(android.widget.ProgressBar(context), LayoutParams(dp(24), dp(24)))
            addView(TextView(context).apply {
                text = context.getString(R.string.act_loading); textSize = 14f; setTextColor(palette.muted)
                setPadding(dp(12), 0, 0, 0)
                accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
        })
    }

    private fun renderLoadError(e: Throwable) {
        releaseMaps()
        list.removeAllViews()
        list.addView(TextView(context).apply {
            text = context.getString(R.string.act_load_failed, loadErrorSummary(e))
            textSize = 14f; setTextColor(palette.pulse); tag = "activities_load_error"
        })
        list.addView(Button(context).apply {
            text = context.getString(R.string.act_load_retry); setOnClickListener { refresh() }
        })
    }

    /** Short activities stay hidden until the user asks for them; the choice lasts while the view lives. */
    private var showShort = false

    private fun render(all: List<Loaded>) {
        releaseMaps()
        list.removeAllViews()
        val shortCount = all.count { ActivityCatalog.isShort(it.entry) }
        val items = if (showShort) all else all.filterNot { ActivityCatalog.isShort(it.entry) }
        if (shortCount > 0) list.addView(TextView(context).apply {
            text = if (showShort) context.getString(R.string.act_short_hide)
                else context.resources.getQuantityString(R.plurals.act_short_hidden, shortCount, shortCount)
            textSize = 13f; setTextColor(palette.accent); tag = "activities_short_toggle"
            setPadding(0, 8, 0, 8)
            setOnClickListener { showShort = !showShort; render(all) }
        })
        if (items.isEmpty()) {
            list.addView(TextView(context).apply { text = context.getString(R.string.act_empty); textSize = 14f; setTextColor(palette.muted) })
            return
        }
        lastItems = all
        // #812 5.1: ISO calendar weeks (Monday–Sunday, local start time), newest first; the current week is open, older
        // weeks are closed; each week and each activity folds on its own, and the user's choice survives a refresh
        val zone = ZoneId.systemDefault()
        val wf = java.time.temporal.WeekFields.ISO
        fun weekKey(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().let { it.get(wf.weekBasedYear()) * 100 + it.get(wf.weekOfWeekBasedYear()) }
        val currentWeek = weekKey(System.currentTimeMillis())
        items.sortedByDescending { it.entry.startMs }.groupBy { weekKey(it.entry.startMs) }.forEach { (week, inWeek) ->
            val monday = Instant.ofEpochMilli(inWeek.first().entry.startMs).atZone(zone).toLocalDate().with(java.time.DayOfWeek.MONDAY)
            val fmt = DateTimeFormatter.ofPattern("dd.MM.")
            val title = context.getString(R.string.act_week_header, week % 100, monday.format(fmt), monday.plusDays(6).format(DateTimeFormatter.ofPattern("dd.MM.yyyy")),
                context.resources.getQuantityString(R.plurals.act_week_count, inWeek.size, inWeek.size))
            fun populate(body: LinearLayout) {
                inWeek.forEach { body.addView(card(it), FoldTiles.params(context, FoldTiles.Level.SUB)) }
            }
            val tile = FoldTiles.create(context, "week_$week", title, week == currentWeek,
                FoldTiles.Level.GROUP, "activity_week_$week", foldPrefs) { body, open ->
                if (open && body.childCount == 0) populate(body)
                if (!open) { inWeek.forEach { maps.remove(it.entry.key)?.release() }; body.removeAllViews() }
            }
            list.addView(tile.root, FoldTiles.params(context, FoldTiles.Level.GROUP))
            // closed weeks build their rows only when opened (no maps or thumbnails for hidden weeks)
            if (tile.isOpen) populate(tile.body)
        }
    }

    private var lastItems: List<Loaded> = emptyList()

    /** Effective sport (#812 5.4): manual choice > explicit FIT sport of the band > none (the suggestion is shown apart). */
    private fun sportOf(item: Loaded): Int? = manualType(item.entry) ?: FitSportType.of(item.entry.band?.sport)

    private fun typeText(item: Loaded): String {
        val sport = sportOf(item)
        val suggested = item.suggestion?.sportId
        return when {
            sport != null -> SportCatalog.label(context, sport)
            suggested != null -> context.getString(R.string.act_suggested, SportCatalog.label(context, suggested))
            else -> context.getString(R.string.act_type_unknown)
        }
    }

    private fun card(item: Loaded): View {
        val e = item.entry
        val zone = ZoneId.systemDefault()
        val start = DateTimeFormatter.ofPattern("EE dd.MM.yy, HH:mm").withZone(zone).format(Instant.ofEpochMilli(e.startMs))
        val summary = if (item.points.size >= 2) PositionTrackSummary.of(item.points.sortedBy { it.timeMs }, emptyList()) else null
        val durationS = e.band?.durationSeconds?.toLong() ?: summary?.durationSeconds
        val facts = listOfNotNull(typeText(item), durationS?.let { duration(it) },
            summary?.takeIf { it.distanceMeters > 0 }?.let { "%.2f km".format(it.distanceMeters / 1000) })
        // #809 G: ascent red, descent green, small, right after the distance; only with reliable altitude
        val title = android.text.SpannableStringBuilder("$start\n${facts.joinToString(" · ")}").also { sb ->
            val el = item.elevation?.takeIf { it.ascentM > 0 || it.descentM > 0 } ?: return@also
            fun add(s: String, c: Int) { val st = sb.length; sb.append(s)
                sb.setSpan(android.text.style.ForegroundColorSpan(c), st, sb.length, 0); sb.setSpan(android.text.style.RelativeSizeSpan(0.85f), st, sb.length, 0) }
            sb.append("  "); add("+${el.ascentM} m", elevUp); sb.append(" "); add(descentText(el.descentM), elevDown)
        }
        fun headerLayout(header: TextView): View {
            item.elevation?.let { el -> header.contentDescription = "$title. " + context.getString(R.string.prof_elev_cd, el.ascentM, el.descentM) }
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
            row.addView(android.widget.ImageView(context).apply {
                setImageResource(SportCatalog.icon(sportOf(item) ?: item.suggestion?.sportId)); setColorFilter(iconTint)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; tag = "activity_icon_${e.key}"
            }, LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) })
            row.addView(header, LayoutParams(0, -2, 1f))
            // The second line uses the full available width even inside the nested tile.
            val actions = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
            TrackThumbView(context, item.points, routePreviewColor).takeIf { it.usable }?.let { actions.addView(it.apply { tag = "activity_thumb_${e.key}" }) }
            actions.addView(View(context), LayoutParams(0, 1, 1f))
            val saved = ActivitySavedStore.isSaved(context, e.key)
            actions.addView(actionIcon(if (saved) R.drawable.ic_pl_bookmark else R.drawable.ic_pl_bookmark_border,
                context.getString(if (saved) R.string.act_unsave else R.string.act_save), palette.indicator) { toggleSaved(item, summary, durationS) }
                .apply { tag = "activity_save_${e.key}" })
            actions.addView(actionIcon(R.drawable.ic_pl_share, context.getString(R.string.act_share), palette.accent) { share(item, summary, durationS) }.apply { tag = "activity_share_${e.key}" })
            // Saved activities cannot be deleted until explicitly unsaved.
            if (!saved) actions.addView(actionIcon(R.drawable.ic_pl_delete, context.getString(R.string.act_delete), palette.pulse) { confirmDelete(item) }.apply {
                tag = "activity_delete_${e.key}"
                if (e.key in deleting) { isEnabled = false; alpha = 0.35f }
            })
            return LinearLayout(context).apply {
                orientation = VERTICAL
                addView(row, LayoutParams(-1, -2))
                addView(actions, LayoutParams(-1, -2))
            }
        }
        val tile = FoldTiles.create(context, "entry_${e.key}", title, false, FoldTiles.Level.SUB,
            "activity_header_${e.key}", foldPrefs, headerLayout = ::headerLayout) { details, open ->
            if (open && details.childCount == 0) fillDetails(details, item, summary)
            if (!open) { maps.remove(e.key)?.release(); details.removeAllViews() }
        }
        tile.root.tag = "activity_${e.key}"
        if (tile.isOpen) fillDetails(tile.body, item, summary)
        return tile.root
    }

    private fun fillDetails(details: LinearLayout, item: Loaded, summary: PositionTrackSummary?) {
        val e = item.entry
        fun line(t: String) = details.addView(TextView(context).apply { text = t; textSize = 14f; setTextColor(palette.ink); setPadding(0, dp(4), 0, 0) })
        val sources = listOfNotNull(e.band?.let { context.getString(R.string.act_source_band) }, e.track?.let { context.getString(R.string.act_source_phone) })
        line(context.getString(R.string.act_sources, sources.joinToString(" + ")))
        e.band?.let { b ->
            if (b.avgHeartRate != null && b.maxHeartRate != null) line(context.getString(R.string.act_hr, b.avgHeartRate.toInt(), b.maxHeartRate.toInt()))
            b.calories?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_kcal, it.toInt())) }
            // #875 K6: the band's own session summary; shown as written, never merged with the phone track's values
            b.distanceMeters?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_band_distance, it / 1000.0)) }
            b.timerSeconds?.takeIf { it > 0 }?.let { s ->
                val m = Math.round(s / 60.0)
                line(context.getString(R.string.act_band_moving, m / 60, m % 60))
            }
            if (summary?.averageSpeedMps == null) b.avgSpeedMps?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_band_speed, it * 3.6)) }
            b.trainingEffect?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_band_te, it)) }
            // #875 K7: further session values as the band wrote them (profile 21.223.0); missing ones stay hidden
            val x = b.extras
            val up = x["activity_total_ascent"]; val down = x["activity_total_descent"]
            if (up != null || down != null) line(context.getString(R.string.act_band_ascent, (up ?: 0.0).toInt(), (down ?: 0.0).toInt()))
            x["activity_avg_cadence"]?.takeIf { it > 0 }?.let { avg ->
                line(context.getString(R.string.act_band_cadence, avg.toInt(), (x["activity_max_cadence"] ?: avg).toInt()))
            }
            x["activity_max_speed"]?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_band_max_speed, it * 3.6)) }
            x["activity_avg_spo2"]?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_band_spo2, it.toInt())) }
            x["activity_avg_stress"]?.let { line(context.getString(R.string.act_band_stress, it.toInt())) }
            x["activity_avg_respiration_rate"]?.takeIf { it > 0 }?.let { avg ->
                line(context.getString(R.string.act_band_resp, avg, x["activity_max_respiration_rate"] ?: avg))
            }
            x["activity_rmssd_hrv"]?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_band_hrv, it.toInt())) }
            x["activity_avg_step_length"]?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_band_step, it / 1000.0)) }
            // #875 K8: altitude as the band wrote it; shown only when min and max are both present
            val lo = x["activity_min_altitude"]; val hi = x["activity_max_altitude"]
            if (lo != null && hi != null) line(context.getString(R.string.act_band_altitude, Math.round(lo).toInt(), Math.round(hi).toInt()))
            if (b.laps.size > 1) {
                line(context.getString(R.string.act_band_laps_header, b.laps.size))
                b.laps.forEachIndexed { i, lap -> line(BandLapText.row(i + 1, lap)) }
            }
        }
        summary?.averageSpeedMps?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_speed, it * 3.6)) }
        if (item.points.size >= 2) {
            val track = MapTrackView(context, item.points)
            maps[e.key] = track
            details.addView(track, LayoutParams(-1, -2).apply { topMargin = dp(10) })
            val scale = TrackSpeeds.scale(TrackSpeeds.smoothed(item.points))
            if (scale != null) {
                details.addView(TextView(context).apply { text = context.getString(R.string.act_legend); textSize = 12f; setTextColor(palette.muted); setPadding(0, dp(6), 0, dp(2)) })
                details.addView(SpeedLegendView(context, scale), LayoutParams(-1, -2))
            } else line(context.getString(R.string.act_single_colour))
        } else line(context.getString(R.string.act_no_gps))
        if (item.pace != null || item.heart.isNotEmpty() || item.oxygen.isNotEmpty()) addMultiSection(details, item)
        item.elevation?.let { addElevationSection(details, e.key, it) }
        if (item.points.size >= 2 && PlaceNameLookup.isEnabled(context)) {
            val placeLine = TextView(context).apply { textSize = 14f; setTextColor(palette.ink); setPadding(0, dp(4), 0, 0); tag = "activity_place_${e.key}" }
            details.addView(placeLine, 1)
            val known = PlaceNameLookup.cached(context, e.key)
            if (known != null) placeLine.text = context.getString(R.string.act_place, PlaceNameLookup.title(context, typeText(item), known))
            else {
                placeLine.text = context.getString(R.string.act_place_loading)
                val main = android.os.Handler(android.os.Looper.getMainLooper())
                Thread {
                    val place = PlaceNameLookup.resolve(context.applicationContext, e.key, item.points)
                    main.post { if (place == null) placeLine.visibility = GONE else placeLine.text = context.getString(R.string.act_place, PlaceNameLookup.title(context, typeText(item), place)) }
                }.start()
            }
        }
        details.addView(TextView(context).apply {
            text = context.getString(R.string.act_change_type); textSize = 14f; setTextColor(palette.accent); setTypeface(null, Typeface.BOLD)
            minHeight = dp(48); gravity = android.view.Gravity.CENTER_VERTICAL; isFocusable = true; isClickable = true
            setOnClickListener { pickType(item) }
        })
    }

    /** #809: a closed, separately openable section; the chart is only built when opened. */
    private fun section(details: LinearLayout, key: String, title: String, build: (LinearLayout) -> Unit) {
        val tile = FoldTiles.create(context, key, title, false, FoldTiles.Level.DETAIL, key, foldPrefs) { body, open ->
            if (open && body.childCount == 0) build(body)
            if (!open) body.removeAllViews()
        }
        details.addView(tile.root, FoldTiles.params(context, FoldTiles.Level.DETAIL))
        if (tile.isOpen) build(tile.body)
    }

    private fun statRow(body: LinearLayout, values: List<Pair<String, String>>, cols: Int, colors: List<Int?> = emptyList()) {
        values.chunked(cols).forEachIndexed { ri, row ->
            val r = LinearLayout(context).apply { orientation = HORIZONTAL; setPadding(0, dp(6), 0, 0) }
            row.forEachIndexed { ci, (label, value) ->
                r.addView(LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(TextView(context).apply { text = label; textSize = 12f; setTextColor(palette.muted) })
                    addView(TextView(context).apply { text = value; textSize = 16f; setTypeface(null, Typeface.BOLD)
                        setTextColor(colors.getOrNull(ri * cols + ci) ?: palette.ink) })
                }, LayoutParams(0, -2, 1f))
            }
            body.addView(r)
        }
    }

    private fun speedText(kmh: Double): String = java.text.NumberFormat.getNumberInstance(resources.configuration.locales[0]).apply {
        maximumFractionDigits = 1
    }.format(kmh) + " km/h"

    private fun addMultiSection(details: LinearLayout, item: Loaded) = section(details,
        "activity_pace_${item.entry.key}", context.getString(R.string.prof_pace)) { body ->
        val series = mutableListOf<ActivityMultiProfile.Series>()
        item.pace?.let { p ->
            val samples = p.speedSamples().map { s ->
                ActivityMultiProfile.Point(s.x + ((TrackSpeeds.precise(item.points).firstOrNull()?.timeMs ?: item.entry.startMs) - item.entry.startMs) / 60_000.0,
                    if (s.stopped) 0.0 else s.y, s.run)
            }
            series += ActivityMultiProfile.Series(context.getString(R.string.prof_speed_label), "km/h", routePreviewColor, samples)
            statRow(body, listOf(context.getString(R.string.prof_avg_pace) to speedText(p.averageSpeedKmh),
                context.getString(R.string.prof_moving) to duration(p.movingS),
                context.getString(R.string.prof_elapsed) to duration(p.elapsedS)), 3)
        }
        series += ActivityMultiProfile.Series(
            context.getString(R.string.prof_heart_label), "bpm", 0xFFE45A68.toInt(), item.heart)
        series += ActivityMultiProfile.Series(
            context.getString(R.string.prof_oxygen_label), "%", 0xFF15A8B5.toInt(), item.oxygen)
        if (item.pace == null) series.add(0, ActivityMultiProfile.Series(
            context.getString(R.string.prof_speed_label), "km/h", routePreviewColor, emptyList()))
        val endMinute = ((item.entry.endMs ?: System.currentTimeMillis()) - item.entry.startMs) / 60_000.0
        val chartEnd = maxOf(endMinute, series.flatMap { it.points }.maxOfOrNull { it.minute } ?: 0.0)
        body.addView(MultiProfilePanel(context, series, chartEnd.coerceAtLeast(0.01), item.entry.key),
            LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val missing = listOfNotNull(
            if (item.pace == null) context.getString(R.string.prof_speed_label) else null,
            if (item.heart.isEmpty()) context.getString(R.string.prof_heart_label) else null,
            if (item.oxygen.isEmpty()) context.getString(R.string.prof_oxygen_label) else null)
        if (missing.isNotEmpty()) body.addView(TextView(context).apply {
            text = context.getString(R.string.prof_missing, missing.joinToString(", "))
            textSize = 12f; setTextColor(palette.muted)
        })
        if (item.oxygen.isNotEmpty()) body.addView(TextView(context).apply {
            text = context.getString(R.string.prof_oxygen_context)
            textSize = 12f; setTextColor(palette.muted)
        })
    }

    private fun addElevationSection(details: LinearLayout, key: String, el: ActivityProfiles.Elevation) = section(details, "activity_elevation_$key", context.getString(R.string.prof_elev)) { body ->
        statRow(body, listOf(context.getString(R.string.prof_ascent) to "+${el.ascentM} m", context.getString(R.string.prof_descent) to descentText(el.descentM),
            context.getString(R.string.prof_highest) to "${el.maxM} m", context.getString(R.string.prof_lowest) to "${el.minM} m"), 2,
            listOf(elevUp, elevDown, null, null))
        body.addView(ProfileChartView(context, el.samples, elevColor, zeroBased = false,
            yLabel = { "${it.toInt()}" }, xLabel = { if (it < 10) "%.1f".format(it) else "${it.toInt()}" },
            marker = { s -> context.getString(R.string.prof_elev_marker, s.x, s.y.toInt()) },
            description = context.getString(R.string.prof_elev_cd, el.ascentM, el.descentM)), LayoutParams(-1, -2).apply { topMargin = dp(8) })
        body.addView(TextView(context).apply { text = context.getString(R.string.prof_elev_note); textSize = 12f; setTextColor(palette.muted); setPadding(0, dp(4), 0, 0) })
    }

    private val routePreviewColor get() = if (palette.dark) 0xFFBB86FC.toInt() else 0xFF7C3AED.toInt()
    private val iconTint get() = if (palette.dark) 0xFF65F5AC.toInt() else palette.accent
    private val elevColor get() = if (palette.dark) 0xFF52DD7A.toInt() else 0xFF1E9E48.toInt()
    private val elevUp get() = if (palette.dark) 0xFFFF6B6B.toInt() else 0xFFC62828.toInt()
    private val elevDown get() = elevColor

    /**
     * #812 5.4: sport picker – "Automatisch vorgeschlagen" (only with evidence, here the track suggestion), "Häufig
     * verwendet" (the five most frequent effective sports of the user's activities; ties alphabetical), then the full
     * alphabetical list in the app language with icons and search. #815 adds up to three advisory recognizer candidates with a short reason.
     */
    private fun pickType(item: Loaded) {
        // #815: recognition runs on a worker (DB reads, model IO); the picker opens with its advisory candidates
        val e = item.entry
        Thread {
            val vector = try { SportRecognizer.vector(context, e.startMs, e.endMs ?: e.startMs, item.points) } catch (_: Exception) { null }
            val result = SportRecognizer.match(context, e.key, null, e.band?.sport, vector)
            val recognized = result?.candidates.orEmpty().filter { SportCatalog.of(it.sport)?.selectable == true }.take(3)
            main.post { showPicker(item, recognized, vector) }
        }.start()
    }

    private fun showPicker(item: Loaded, recognized: List<de.pulselibre.activities.recognition.SportRecognition.Candidate>,
                           vector: de.pulselibre.activities.recognition.SportRecognition.Vector?) {
        val collator = java.text.Collator.getInstance(context.resources.configuration.locales[0])
        val suggested = (recognized.map { it.sport } + listOfNotNull(item.suggestion?.sportId)).distinct().filter { SportCatalog.of(it)?.selectable == true }
        val reasons = recognized.associate { it.sport to SportRecognizer.reason(context, it) }
        val frequent = lastItems.mapNotNull { sportOf(it) }.filter { SportCatalog.of(it)?.selectable == true }
            .groupingBy { it }.eachCount().entries
            .sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenComparator { a, b -> collator.compare(SportCatalog.label(context, a.key), SportCatalog.label(context, b.key)) })
            .take(5).map { it.key }
        val all = SportCatalog.selectable(context)
        lateinit var dialog: AlertDialog
        val content = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(4)) }
        val search = android.widget.EditText(context).apply { hint = context.getString(R.string.act_sport_search); setSingleLine(true); minHeight = dp(48); tag = "sport_search" }
        val listBox = LinearLayout(context).apply { orientation = VERTICAL }
        fun option(id: Int) = LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; minimumHeight = dp(48); isClickable = true; isFocusable = true
            tag = "sport_option_$id"
            addView(android.widget.ImageView(context).apply { setImageResource(SportCatalog.icon(id)); setColorFilter(iconTint) }, LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(12) })
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(TextView(context).apply { text = SportCatalog.label(context, id); textSize = 15f; setTextColor(palette.ink) })
                reasons[id]?.let { r -> addView(TextView(context).apply { text = r; textSize = 12f; setTextColor(palette.muted) }) }
            }, LayoutParams(0, -2, 1f))
            setOnClickListener {
                ActivityTypeStore.set(context, item.entry.key, id); dialog.dismiss(); refresh()
                // explicit manual choice = the only training signal (no-op while learning is off)
                Thread { SportRecognizer.confirm(context, item.entry.key, id, vector) }.start()
            }
        }
        fun section(title: Int) = TextView(context).apply { text = context.getString(title); textSize = 12f; setTypeface(null, Typeface.BOLD); setTextColor(palette.muted); setPadding(0, dp(10), 0, dp(2)) }
        fun fill(query: String) {
            listBox.removeAllViews()
            val q = query.trim().lowercase(context.resources.configuration.locales[0])
            if (q.isEmpty()) {
                if (suggested.isNotEmpty()) { listBox.addView(section(R.string.act_sport_suggested)); suggested.forEach { listBox.addView(option(it)) } }
                if (frequent.isNotEmpty()) { listBox.addView(section(R.string.act_sport_frequent)); frequent.forEach { listBox.addView(option(it)) } }
                listBox.addView(section(R.string.act_sport_all))
            }
            all.filter { q.isEmpty() || context.getString(it.label).lowercase(context.resources.configuration.locales[0]).contains(q) }
                .forEach { listBox.addView(option(it.id)) }
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = fill(s?.toString().orEmpty())
        })
        fill("")
        content.addView(search); content.addView(listBox)
        dialog = AlertDialog.Builder(context).setTitle(R.string.act_change_type)
            .setView(android.widget.ScrollView(context).apply { addView(content) })
            .setNegativeButton(R.string.action_cancel, null).create()
        dialog.show()
    }

    /** Standard Material symbols (share, delete); the label is the accessibility text and the long-press tooltip. */
    private fun actionIcon(icon: Int, label: String, color: Int, onClick: () -> Unit) = android.widget.ImageView(context).apply {
        setImageResource(icon); setColorFilter(color)
        scaleType = android.widget.ImageView.ScaleType.CENTER
        minimumHeight = dp(48); minimumWidth = dp(48)
        contentDescription = label
        androidx.core.view.ViewCompat.setTooltipText(this, label)
        isFocusable = true; isClickable = true
        background = android.util.TypedValue().let { tv ->
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            androidx.core.content.ContextCompat.getDrawable(context, tv.resourceId)
        }
        setOnClickListener { onClick() }
    }

    private fun share(item: Loaded, summary: PositionTrackSummary?, durationS: Long?) {
        val e = item.entry
        val zone = ZoneId.systemDefault()
        // #811: activity start in the phone's locale, not the export time
        val date = DateTimeFormatter.ofPattern("EE dd.MM.yyyy · HH:mm", resources.configuration.locales[0]).withZone(zone).format(Instant.ofEpochMilli(e.startMs))
        val distance = summary?.takeIf { it.distanceMeters > 0 && item.points.size >= 2 }?.let { "%.2f km".format(it.distanceMeters / 1000) }
        // five values in the fixed order of #811; a missing value drops its group (no zero placeholders)
        val tiles = listOfNotNull(
            durationS?.let { ActivityShareImage.Tile(context.getString(R.string.act_tile_duration), duration(it)) },
            summary?.averageSpeedMps?.takeIf { it > 0 }?.let { ActivityShareImage.Tile(context.getString(R.string.act_tile_speed), "%.1f km/h".format(it * 3.6)) },
            e.band?.avgHeartRate?.let { ActivityShareImage.Tile(context.getString(R.string.act_tile_hr_avg), "${it.toInt()} bpm") },
            e.band?.maxHeartRate?.let { ActivityShareImage.Tile(context.getString(R.string.act_tile_hr_max), "${it.toInt()} bpm") },
            e.band?.calories?.takeIf { it > 0 }?.let { ActivityShareImage.Tile(context.getString(R.string.act_tile_kcal), "${it.toInt()} kcal") })
        val failed = { android.widget.Toast.makeText(context, R.string.act_share_failed, android.widget.Toast.LENGTH_LONG).show() }
        // owner 29.11.: the display name from Config goes into the image (none = no name); the place (if on) into the title
        val name = context.getSharedPreferences(de.pulselibre.SpO2DisplaySettings.STORE, android.content.Context.MODE_PRIVATE)
            .getString("display_name", null)?.trim()?.takeIf { it.isNotEmpty() }
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        fun build(withAvatar: Boolean) = Thread {
            val place = PlaceNameLookup.resolve(context.applicationContext, e.key, item.points)
            // #1025: the local profile picture only after the explicit per-share opt-in; never a placeholder photo
            val avatar = if (withAvatar) try { de.pulselibre.avatar.AvatarStore.read(context.applicationContext) } catch (_: Exception) { null } else null
            main.post {
                try {
                    ActivityShareImage.share(context, ActivityShareImage.Content(
                        title = PlaceNameLookup.title(context, typeText(item), place), owner = name, date = date,
                        distance = distance, heroFallback = if (distance == null) durationS?.let { duration(it) } else null,
                        elevation = item.elevation?.let { el -> "+${el.ascentM} m" to descentText(el.descentM) },
                        tiles = if (distance == null) tiles.drop(if (durationS != null) 1 else 0) else tiles,
                        points = item.points, pace = item.pace, height = item.elevation, avatar = avatar,
                        sportIcon = SportCatalog.icon(sportOf(item) ?: item.suggestion?.sportId)), failed)
                } catch (_: Exception) { failed() }
            }
        }.start()
        if (!de.pulselibre.avatar.AvatarStore.exists(context)) { build(false); return }
        val box = android.widget.CheckBox(context).apply {
            text = context.getString(R.string.share_avatar_opt_in); isChecked = false; tag = "share_avatar_opt_in"
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        android.app.AlertDialog.Builder(context)
            .setTitle(R.string.act_share)
            .setView(android.widget.FrameLayout(context).apply { setPadding(pad, pad / 2, pad, 0); addView(box) })
            .setPositiveButton(R.string.act_share) { _, _ -> build(box.isChecked) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** #792 (owner 29.11.): keep a stable snapshot for analyses and training progress, or remove the mark. */
    private fun toggleSaved(item: Loaded, summary: PositionTrackSummary?, durationS: Long?) {
        val e = item.entry
        if (ActivitySavedStore.isSaved(context, e.key)) {
            ActivitySavedStore.unsave(context, e.key)
            android.widget.Toast.makeText(context, R.string.act_unsaved_toast, android.widget.Toast.LENGTH_SHORT).show()
        } else {
            val json = org.json.JSONObject().put("startMs", e.startMs).put("endMs", e.endMs ?: org.json.JSONObject.NULL)
                .put("sport", sportOf(item) ?: item.suggestion?.sportId ?: org.json.JSONObject.NULL)
                .put("durationS", durationS ?: org.json.JSONObject.NULL)
                .put("distanceM", summary?.distanceMeters ?: org.json.JSONObject.NULL)
                .put("avgSpeedMps", summary?.averageSpeedMps ?: org.json.JSONObject.NULL)
                .put("avgHr", e.band?.avgHeartRate ?: org.json.JSONObject.NULL)
                .put("maxHr", e.band?.maxHeartRate ?: org.json.JSONObject.NULL)
                .put("kcal", e.band?.calories ?: org.json.JSONObject.NULL)
                .put("trackPoints", item.points.size)
                .put("savedAtMs", System.currentTimeMillis())
            ActivitySavedStore.save(context, e.key, json.toString())
            android.widget.Toast.makeText(context, R.string.act_saved_toast, android.widget.Toast.LENGTH_SHORT).show()
        }
        refresh()
    }

    /** Removes the activity FIT source, its measurements and phone track after source ownership is proven. */
    private fun confirmDelete(item: Loaded) {
        val e = item.entry
        if (e.key in deleting) {
            android.widget.Toast.makeText(context, R.string.act_deleting, android.widget.Toast.LENGTH_LONG).show(); return
        }
        if (ActivitySavedStore.isSaved(context, e.key)) {
            android.widget.Toast.makeText(context, R.string.act_delete_saved, android.widget.Toast.LENGTH_LONG).show(); return
        }
        if (e.track != null && e.track.endMs == null) {
            android.widget.Toast.makeText(context, R.string.act_delete_running, android.widget.Toast.LENGTH_LONG).show(); return
        }
        AlertDialog.Builder(context)
            // The list can rebuild under the dialog (e.g. during a band download); name the exact activity being deleted.
            .setTitle(context.getString(R.string.act_delete_title_named,
                DateTimeFormatter.ofPattern("EE dd.MM.yy, HH:mm", resources.configuration.locales[0])
                    .withZone(java.time.ZoneId.systemDefault()).format(Instant.ofEpochMilli(e.startMs))))
            .setMessage(if (e.band != null) R.string.act_delete_message_band else R.string.act_delete_message_track)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.act_delete) { _, _ ->
                deleting += e.key
                findViewWithTag<View>("activity_delete_${e.key}")?.apply { isEnabled = false; alpha = 0.35f }
                android.widget.Toast.makeText(context, R.string.act_deleting, android.widget.Toast.LENGTH_LONG).show()
                deleteNow(item)
            }
            .show()
    }

    private fun deleteNow(item: Loaded) {
        val e = item.entry
        Thread {
            var failure: Exception? = null
            val result = if (e.band != null) try {
                // Retrying is safe: a committed deletion answers ALREADY_DELETED on the next attempt.
                de.pulselibre.CirqaSqliteBusyRetry.runPatiently {
                    de.pulselibre.UnifiedMeasurements.exclusiveOfRefresh {
                        CirqaDatabase(context).use { ActivityDataDeletion.delete(context, it.writableDatabase, e.startMs) }
                    }
                }
            } catch (ex: Exception) { failure = ex; ActivityDataDeletion.Result.STORAGE_ERROR }
            else ActivityDataDeletion.Result.DELETED
            if (result != ActivityDataDeletion.Result.DELETED && result != ActivityDataDeletion.Result.ALREADY_DELETED) {
                val message = when (result) {
                    ActivityDataDeletion.Result.MISSING_ACTIVITY_RECORD -> R.string.act_delete_activity_missing
                    ActivityDataDeletion.Result.MISSING_PROVENANCE -> R.string.act_delete_provenance_missing
                    ActivityDataDeletion.Result.MULTIPLE_FIT_SOURCES -> R.string.act_delete_multiple_sources
                    ActivityDataDeletion.Result.PARTIAL_PROVENANCE -> R.string.act_delete_partial_provenance
                    ActivityDataDeletion.Result.SOURCE_TYPE_UNVERIFIED -> R.string.act_delete_source_type_unverified
                    ActivityDataDeletion.Result.SOURCE_ORIGINAL_UNAVAILABLE -> R.string.act_delete_source_original_unavailable
                    ActivityDataDeletion.Result.NOT_ACTIVITY_FIT -> R.string.act_delete_not_activity_fit
                    ActivityDataDeletion.Result.MULTIPLE_ACTIVITIES_IN_SOURCE -> R.string.act_delete_multiple_activities
                    ActivityDataDeletion.Result.MISSING_SOURCE_RECORD -> R.string.act_delete_source_record_missing
                    ActivityDataDeletion.Result.AGGREGATE_REQUIRES_REBUILD -> R.string.act_delete_aggregate_blocked
                    ActivityDataDeletion.Result.STORAGE_ERROR -> R.string.act_delete_storage_error
                    ActivityDataDeletion.Result.DELETED, ActivityDataDeletion.Result.ALREADY_DELETED -> R.string.act_delete_storage_error
                }
                // A dialog stays readable (a toast cut the cause off on the S10) and names the exception, never values.
                val detail = failure?.let { loadErrorSummary(it) }
                main.post {
                    deleting -= e.key
                    AlertDialog.Builder(context)
                        .setMessage(context.getString(message) + (detail?.let { "\n\n$it" } ?: ""))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                    refresh()
                }
                return@Thread
            }
            try {
                e.track?.let { t -> PositionTrackStore(context).use { it.deleteSession(t.id) } }
            } catch (_: Exception) {
                main.post { deleting -= e.key; android.widget.Toast.makeText(context, R.string.act_delete_track_failed, android.widget.Toast.LENGTH_LONG).show(); refresh() }
                return@Thread
            }
            ActivityTypeStore.remove(context, e.key, *listOfNotNull(e.track?.let { "gps:${it.startMs}" }).toTypedArray())
            ActivityHiddenStore.hide(context, e.key)
            try { SportRecognizer.forget(context, e.key) } catch (_: Exception) {}
            main.post { deleting -= e.key; android.widget.Toast.makeText(context, R.string.act_deleted, android.widget.Toast.LENGTH_SHORT).show(); foldPrefs.edit().remove("entry_${e.key}").remove("activity_pace_${e.key}").remove("activity_elevation_${e.key}").apply(); maps.remove(e.key)?.release(); refresh() }
        }.start()
    }

    /** Called when the tab is left: no map keeps rendering or loading tiles in the background. */
    fun releaseMaps() {
        generation++
        maps.values.forEach { it.release() }
        maps.clear()
    }

    /**
     * #803/10: a type chosen while the entry was a phone track ("gps:<start>") stays visible after the band session is
     * imported and the entry becomes "band:<start>". A choice made on the merged entry wins; nothing is overwritten.
     */
    private fun manualType(e: ActivityEntry): Int? =
        ActivityTypeStore.get(context, e.key) ?: e.track?.let { ActivityTypeStore.get(context, "gps:${it.startMs}") }

    private fun duration(seconds: Long): String =
        if (seconds >= 3600) "%d:%02d h".format(seconds / 3600, seconds % 3600 / 60) else "%d:%02d min".format(seconds / 60, seconds % 60)

    companion object {
        /** Exception type, its message's first line and the first app frame; enough to locate a failing read. */
        /** Runs [refresh]; a busy/locked database is skipped (false) instead of failing the read. Other errors propagate. */
        internal fun refreshBestEffort(isBusy: (Throwable) -> Boolean = de.pulselibre.UnifiedMeasurements::isSqliteBusy,
                                       refresh: () -> Unit): Boolean = de.pulselibre.UnifiedMeasurements.bestEffort(isBusy, refresh)

        internal fun loadErrorSummary(e: Throwable): String {
            val root = generateSequence(e) { it.cause }.last()
            val frame = root.stackTrace.firstOrNull { it.className.startsWith("de.pulselibre") }
                ?: e.stackTrace.firstOrNull { it.className.startsWith("de.pulselibre") }
            return buildString {
                append(root.javaClass.simpleName)
                root.message?.lineSequence()?.firstOrNull()?.take(160)?.let { append(": ").append(it) }
                frame?.let { append(" @ ").append(it.className.substringAfterLast('.')).append(':').append(it.lineNumber) }
            }
        }

        internal fun readProfileMetric(db: android.database.sqlite.SQLiteDatabase, start: Long, end: Long,
            primary: String, alternate: String, min: Double, max: Double, oxygen: Boolean): List<ActivityMultiProfile.Point> {
            val rows = mutableListOf<Pair<Long, Double>>()
            db.rawQuery(
                """SELECT measured_at_ms, value FROM unified_measurements
                   WHERE origin = 'band' AND fit_message IN (20, ?) AND display_duplicate = 0
                   AND metric IN (?, ?) AND measured_at_ms >= ? AND measured_at_ms <= ?
                   AND device_id = (SELECT CASE WHEN COUNT(DISTINCT device_id) = 1 THEN MIN(device_id) END
                       FROM observations WHERE metric = 'activity_duration' AND measured_at_ms = ?)
                   ORDER BY measured_at_ms""",
                arrayOf(if (oxygen) "269" else "20", primary, alternate, start.toString(), end.toString(), start.toString())
            ).use { cursor -> while (cursor.moveToNext()) rows += cursor.getLong(0) to cursor.getDouble(1) }
            return ActivityMultiProfile.measurements(rows, start, end, min, max)
        }
        /** FIT session values are stored with the session start as measured_at; one row per start time. */
        fun readBandSessions(db: android.database.sqlite.SQLiteDatabase): List<BandSession> {
            val byStart = LinkedHashMap<Long, MutableMap<String, Double>>()
            db.rawQuery(
                "SELECT measured_at_ms, metric, value FROM observations WHERE metric IN ('activity_duration','activity_avg_heart_rate','activity_max_heart_rate','activity_calories','activity_sport'," +
                    "'activity_distance','activity_timer_time','activity_avg_speed','activity_training_effect')",
                null
            ).use { c -> while (c.moveToNext()) byStart.getOrPut(c.getLong(0)) { HashMap() }[c.getString(1)] = c.getDouble(2) }
            // #875 K7: further session values and the laps
            val extraKeys = SESSION_EXTRAS.joinToString(",") { "'$it'" }
            db.rawQuery("SELECT measured_at_ms, metric, value FROM observations WHERE metric IN ($extraKeys)", null)
                .use { c -> while (c.moveToNext()) byStart[c.getLong(0)]?.put(c.getString(1), c.getDouble(2)) }
            val lapsAt = LinkedHashMap<Long, MutableMap<String, Double>>()
            db.rawQuery("SELECT measured_at_ms, metric, value FROM observations WHERE metric LIKE 'lap\\_%' ESCAPE '\\'", null)
                .use { c -> while (c.moveToNext()) lapsAt.getOrPut(c.getLong(0)) { HashMap() }[c.getString(1)] = c.getDouble(2) }
            val sessions = byStart.mapNotNull { (start, v) ->
                val d = v["activity_duration"] ?: return@mapNotNull null
                if (d <= 0) null else BandSession(start, d, v["activity_avg_heart_rate"], v["activity_max_heart_rate"], v["activity_calories"], v["activity_sport"]?.toInt(),
                    v["activity_distance"], v["activity_timer_time"], v["activity_avg_speed"], v["activity_training_effect"],
                    extras = v.filterKeys { it in SESSION_EXTRAS })
            }
            return BandLaps.assign(sessions, lapsAt.map { (at, v) -> BandLap(at, v) })
        }

        private val SESSION_EXTRAS = setOf("activity_total_ascent", "activity_total_descent", "activity_avg_cadence",
            "activity_max_cadence", "activity_max_speed", "activity_avg_spo2", "activity_avg_stress",
            "activity_avg_respiration_rate", "activity_max_respiration_rate", "activity_rmssd_hrv", "activity_avg_step_length",
            "activity_avg_altitude", "activity_min_altitude", "activity_max_altitude")
    }
}

/** #1032: no negative zero ("−0 m"). */
internal fun descentText(m: Int): String = if (m > 0) "−$m m" else "0 m"

/** #875 K7: one lap line "n · mm:ss · km · Ø/max bpm"; missing values are left out, never shown as 0. */
internal object BandLapText {
    fun parts(n: Int, lap: BandLap): List<String> {
        val v = lap.values
        return listOfNotNull("$n.",
            v[FitHistoricalObservations.Metric.LAP_ELAPSED_TIME.name.lowercase()]?.takeIf { it > 0 }?.let { s -> val t = Math.round(s); "%d:%02d".format(t / 60, t % 60) },
            v[FitHistoricalObservations.Metric.LAP_DISTANCE.name.lowercase()]?.takeIf { it > 0 }?.let { "%.2f km".format(java.util.Locale.ROOT, it / 1000.0) },
            v["lap_avg_heart_rate"]?.takeIf { it > 0 }?.let { avg ->
                v["lap_max_heart_rate"]?.takeIf { it > 0 }?.let { "Ø ${avg.toInt()} / max ${it.toInt()} bpm" } ?: "Ø ${avg.toInt()} bpm"
            })
    }
    fun row(n: Int, lap: BandLap): String = parts(n, lap).joinToString(" · ")
}


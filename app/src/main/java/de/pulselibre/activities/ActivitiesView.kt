package de.pulselibre.activities

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import de.pulselibre.AppPalette
import de.pulselibre.CirqaDatabase
import de.pulselibre.R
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
    private val expanded = mutableSetOf<String>()
    private val maps = mutableMapOf<String, MapTrackView>()
    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    /** #809: both profiles are computed here, on the loading thread; null = quality too low, section hidden. */
    private data class Loaded(val entry: ActivityEntry, val points: List<PositionPoint>, val suggestion: ActivityType?,
        val pace: ActivityProfiles.Pace? = null, val elevation: ActivityProfiles.Elevation? = null)

    init {
        orientation = VERTICAL; tag = "activities_view"
        addView(TextView(context).apply { text = context.getString(R.string.act_title); textSize = 22f; setTypeface(null, Typeface.BOLD); setTextColor(palette.ink) })
        addView(TextView(context).apply {
            text = context.getString(R.string.act_intro); textSize = 13f; setTextColor(palette.muted); setPadding(0, dp(4), 0, dp(8))
        })
        addView(list)
    }

    /** #803/12: results of an older refresh, or one finished after the tab was left, are dropped (no late map). */
    private var generation = 0

    /** Reads in the background; the tab never blocks on the database. */
    fun refresh() {
        val gen = ++generation
        Thread {
            val loaded = try { load() } catch (_: Exception) { emptyList() }
            main.post { if (gen == generation && isShown) render(loaded) }
        }.start()
    }

    private fun load(): List<Loaded> {
        val sessions = CirqaDatabase(context).use { db -> readBandSessions(db.readableDatabase) }
        PositionTrackStore(context).use { store ->
            val tracks = store.sessions()
            return ActivityCatalog.merge(sessions, tracks, System.currentTimeMillis())
                .filterNot { ActivityHiddenStore.isHidden(context, it.key) }.map { e ->
                val pts = e.track?.let { store.points(it.id) }.orEmpty()
                Loaded(e, pts, ActivityTypeSuggestion.suggest(pts), ActivityProfiles.pace(pts), ActivityProfiles.elevation(pts))
            }
        }
    }

    private fun render(items: List<Loaded>) {
        releaseMaps()
        list.removeAllViews()
        if (items.isEmpty()) {
            list.addView(TextView(context).apply { text = context.getString(R.string.act_empty); textSize = 14f; setTextColor(palette.muted) })
            return
        }
        lastItems = items
        // #812 5.1: ISO calendar weeks (Monday–Sunday, local start time), newest first; the current week is open, older
        // weeks are closed; each week and each activity folds on its own, and the user's choice survives a refresh
        val zone = ZoneId.systemDefault()
        val wf = java.time.temporal.WeekFields.ISO
        fun weekKey(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().let { it.get(wf.weekBasedYear()) * 100 + it.get(wf.weekOfWeekBasedYear()) }
        val currentWeek = weekKey(System.currentTimeMillis())
        items.sortedByDescending { it.entry.startMs }.groupBy { weekKey(it.entry.startMs) }.forEach { (week, inWeek) ->
            val monday = Instant.ofEpochMilli(inWeek.first().entry.startMs).atZone(zone).toLocalDate().with(java.time.DayOfWeek.MONDAY)
            val open = weekOpen[week] ?: (week == currentWeek)
            val body = LinearLayout(context).apply { orientation = VERTICAL; visibility = if (open) VISIBLE else GONE }
            val fmt = DateTimeFormatter.ofPattern("dd.MM.")
            val title = context.getString(R.string.act_week_header, week % 100, monday.format(fmt), monday.plusDays(6).format(DateTimeFormatter.ofPattern("dd.MM.yyyy")),
                context.resources.getQuantityString(R.plurals.act_week_count, inWeek.size, inWeek.size))
            val head = TextView(context).apply {
                text = (if (open) "−  " else "+  ") + title; textSize = 15f; setTypeface(null, Typeface.BOLD); setTextColor(palette.ink)
                minHeight = dp(48); gravity = android.view.Gravity.CENTER_VERTICAL; isClickable = true; isFocusable = true; tag = "activity_week_$week"
                setOnClickListener {
                    val nowOpen = body.visibility != VISIBLE
                    weekOpen[week] = nowOpen
                    body.visibility = if (nowOpen) VISIBLE else GONE
                    text = (if (nowOpen) "−  " else "+  ") + title
                    if (nowOpen && body.childCount == 0) inWeek.forEach { body.addView(card(it), LayoutParams(-1, -2).apply { bottomMargin = dp(10) }) }
                    if (!nowOpen) { inWeek.forEach { maps.remove(it.entry.key)?.release() }; body.removeAllViews() }
                }
            }
            list.addView(head)
            list.addView(body)
            // closed weeks build their rows only when opened (no maps or thumbnails for hidden weeks)
            if (open) inWeek.forEach { body.addView(card(it), LayoutParams(-1, -2).apply { bottomMargin = dp(10) }) }
        }
    }

    private var lastItems: List<Loaded> = emptyList()
    private val weekOpen = mutableMapOf<Int, Boolean>()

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
        val box = LinearLayout(context).apply {
            orientation = VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply { setColor(palette.card); cornerRadius = dp(16).toFloat() }
            tag = "activity_${e.key}"
        }
        val zone = ZoneId.systemDefault()
        val start = DateTimeFormatter.ofPattern("EE dd.MM.yy, HH:mm").withZone(zone).format(Instant.ofEpochMilli(e.startMs))
        val summary = if (item.points.size >= 2) PositionTrackSummary.of(item.points.sortedBy { it.timeMs }, emptyList()) else null
        val durationS = e.band?.durationSeconds?.toLong() ?: summary?.durationSeconds
        val facts = listOfNotNull(typeText(item), durationS?.let { duration(it) },
            summary?.takeIf { it.distanceMeters > 0 }?.let { "%.2f km".format(it.distanceMeters / 1000) })
        // #809 G: ascent red, descent green, small, right after the distance; only with reliable altitude
        fun headerText(open: Boolean): CharSequence = android.text.SpannableStringBuilder("${if (open) "−" else "+"}  $start\n${facts.joinToString(" · ")}").also { sb ->
            val el = item.elevation ?: return@also
            fun add(s: String, c: Int) { val st = sb.length; sb.append(s)
                sb.setSpan(android.text.style.ForegroundColorSpan(c), st, sb.length, 0); sb.setSpan(android.text.style.RelativeSizeSpan(0.85f), st, sb.length, 0) }
            sb.append("  "); add("+${el.ascentM} m", elevUp); sb.append(" "); add("−${el.descentM} m", elevDown)
        }
        val header = TextView(context).apply {
            text = headerText(e.key in expanded)
            item.elevation?.let { el -> contentDescription = "$text. " + context.getString(R.string.prof_elev_cd, el.ascentM, el.descentM) }
            textSize = 15f; setTextColor(palette.ink); setTypeface(null, Typeface.BOLD)
            minHeight = dp(48); isFocusable = true; isClickable = true
        }
        val details = LinearLayout(context).apply { orientation = VERTICAL; visibility = if (e.key in expanded) VISIBLE else GONE }
        header.setOnClickListener {
            if (!expanded.remove(e.key)) expanded.add(e.key)
            val open = e.key in expanded
            if (open && details.childCount == 0) fillDetails(details, item, summary)
            if (!open) { maps.remove(e.key)?.release(); details.removeAllViews() }
            details.visibility = if (open) VISIBLE else GONE
            header.text = headerText(open)
        }
        if (e.key in expanded) fillDetails(details, item, summary)
        // #792: share and delete sit in the row itself, visible collapsed and expanded
        val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        // #812 5.2: sport icon on the left, also when folded (tinted; mint in the dark design)
        row.addView(android.widget.ImageView(context).apply {
            setImageResource(SportCatalog.icon(sportOf(item) ?: item.suggestion?.sportId)); setColorFilter(iconTint)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; tag = "activity_icon_${e.key}"
        }, LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) })
        // S25 test 30.11.: title gets the full width; thumbnail and actions sit on a second line (no 5-line wrap)
        val column = LinearLayout(context).apply { orientation = VERTICAL }
        column.addView(header, LayoutParams(-1, -2))
        val actions = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        column.addView(actions, LayoutParams(-1, -2))
        row.addView(column, LayoutParams(0, -2, 1f))
        // #812 5.5: route miniature (no map, offline) – left out without a usable GPS track
        TrackThumbView(context, item.points, iconTint).takeIf { it.usable }?.let { actions.addView(it.apply { tag = "activity_thumb_${e.key}" }) }
        actions.addView(android.view.View(context), LayoutParams(0, 1, 1f))
        val saved = ActivitySavedStore.isSaved(context, e.key)
        actions.addView(actionIcon(if (saved) R.drawable.ic_pl_bookmark else R.drawable.ic_pl_bookmark_border,
            context.getString(if (saved) R.string.act_unsave else R.string.act_save), palette.indicator) { toggleSaved(item, summary, durationS) }
            .apply { tag = "activity_save_${e.key}" })
        actions.addView(actionIcon(R.drawable.ic_pl_share, context.getString(R.string.act_share), palette.accent) { share(item, summary, durationS) }.apply { tag = "activity_share_${e.key}" })
        // owner 29.11.: activities saved for analyses show no delete symbol at all
        if (!saved) actions.addView(actionIcon(R.drawable.ic_pl_delete, context.getString(R.string.act_delete), palette.pulse) { confirmDelete(item) }.apply { tag = "activity_delete_${e.key}" })
        box.addView(row); box.addView(details)
        return box
    }

    private fun fillDetails(details: LinearLayout, item: Loaded, summary: PositionTrackSummary?) {
        val e = item.entry
        fun line(t: String) = details.addView(TextView(context).apply { text = t; textSize = 14f; setTextColor(palette.ink); setPadding(0, dp(4), 0, 0) })
        val sources = listOfNotNull(e.band?.let { context.getString(R.string.act_source_band) }, e.track?.let { context.getString(R.string.act_source_phone) })
        line(context.getString(R.string.act_sources, sources.joinToString(" + ")))
        e.band?.let { b ->
            if (b.avgHeartRate != null && b.maxHeartRate != null) line(context.getString(R.string.act_hr, b.avgHeartRate.toInt(), b.maxHeartRate.toInt()))
            b.calories?.takeIf { it > 0 }?.let { line(context.getString(R.string.act_kcal, it.toInt())) }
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
        item.pace?.let { addPaceSection(details, it) }
        item.elevation?.let { addElevationSection(details, it) }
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
    private fun section(details: LinearLayout, title: String, build: (LinearLayout) -> Unit) {
        val body = LinearLayout(context).apply { orientation = VERTICAL; visibility = GONE }
        val head = TextView(context).apply {
            text = "▸  $title"; textSize = 15f; setTextColor(palette.accent); setTypeface(null, Typeface.BOLD)
            minHeight = dp(48); gravity = android.view.Gravity.CENTER_VERTICAL; isFocusable = true; isClickable = true
            setOnClickListener {
                val open = body.visibility != VISIBLE
                if (open && body.childCount == 0) build(body)
                if (!open) body.removeAllViews()
                body.visibility = if (open) VISIBLE else GONE
                text = "${if (open) "▾" else "▸"}  $title"
            }
        }
        details.addView(head); details.addView(body)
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

    private fun addPaceSection(details: LinearLayout, p: ActivityProfiles.Pace) = section(details, context.getString(R.string.prof_pace)) { body ->
        val stats = mutableListOf(context.getString(R.string.prof_avg_pace) to speedText(p.averageSpeedKmh),
            context.getString(R.string.prof_moving) to duration(p.movingS), context.getString(R.string.prof_elapsed) to duration(p.elapsedS))
        statRow(body, stats, 3)
        p.bestSpeedKmh?.let { statRow(body, listOf(context.getString(R.string.prof_best_pace) to speedText(it)), 3) }
        body.addView(ProfileChartView(context, p.speedSamples(), paceColor, zeroBased = true,
            yLabel = ::speedText, xLabel = { "${it.toInt()} min" },
            marker = { s -> if (s.stopped) context.getString(R.string.prof_pace_stopped, s.x.toInt()) else context.getString(R.string.prof_pace_marker, s.x.toInt(), speedText(s.y), s.extra) },
            description = context.getString(R.string.prof_pace_cd, speedText(p.averageSpeedKmh))), LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun addElevationSection(details: LinearLayout, el: ActivityProfiles.Elevation) = section(details, context.getString(R.string.prof_elev)) { body ->
        statRow(body, listOf(context.getString(R.string.prof_ascent) to "+${el.ascentM} m", context.getString(R.string.prof_descent) to "−${el.descentM} m",
            context.getString(R.string.prof_highest) to "${el.maxM} m", context.getString(R.string.prof_lowest) to "${el.minM} m"), 2,
            listOf(elevUp, elevDown, null, null))
        body.addView(ProfileChartView(context, el.samples, elevColor, zeroBased = false,
            yLabel = { "${it.toInt()}" }, xLabel = { if (it < 10) "%.1f".format(it) else "${it.toInt()}" },
            marker = { s -> context.getString(R.string.prof_elev_marker, s.x, s.y.toInt()) },
            description = context.getString(R.string.prof_elev_cd, el.ascentM, el.descentM)), LayoutParams(-1, -2).apply { topMargin = dp(8) })
        body.addView(TextView(context).apply { text = context.getString(R.string.prof_elev_note); textSize = 12f; setTextColor(palette.muted); setPadding(0, dp(4), 0, 0) })
    }

    private val iconTint get() = if (palette.dark) 0xFF65F5AC.toInt() else palette.accent
    private val paceColor get() = if (palette.dark) 0xFFFFA040.toInt() else 0xFFE67300.toInt()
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
        Thread {
            val place = PlaceNameLookup.resolve(context.applicationContext, e.key, item.points)
            main.post {
                try {
                    ActivityShareImage.share(context, ActivityShareImage.Content(
                        title = PlaceNameLookup.title(context, typeText(item), place), owner = name, date = date,
                        distance = distance, heroFallback = if (distance == null) durationS?.let { duration(it) } else null,
                        elevation = item.elevation?.let { el -> "+${el.ascentM} m" to "−${el.descentM} m" },
                        tiles = if (distance == null) tiles.drop(if (durationS != null) 1 else 0) else tiles,
                        points = item.points, pace = item.pace, height = item.elevation), failed)
                } catch (_: Exception) { failed() }
            }
        }.start()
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

    /** #792: deletes the phone track and the user's type; band health values stay stored, the entry is only hidden. */
    private fun confirmDelete(item: Loaded) {
        val e = item.entry
        if (ActivitySavedStore.isSaved(context, e.key)) {
            android.widget.Toast.makeText(context, R.string.act_delete_saved, android.widget.Toast.LENGTH_LONG).show(); return
        }
        if (e.track != null && e.track.endMs == null) {
            android.widget.Toast.makeText(context, R.string.act_delete_running, android.widget.Toast.LENGTH_LONG).show(); return
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.act_delete_title)
            .setMessage(if (e.band != null) R.string.act_delete_message_band else R.string.act_delete_message_track)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.act_delete) { _, _ -> deleteNow(item) }
            .show()
    }

    private fun deleteNow(item: Loaded) {
        val e = item.entry
        Thread {
            try { e.track?.let { t -> PositionTrackStore(context).use { it.deleteSession(t.id) } } } catch (_: Exception) {}
            ActivityTypeStore.remove(context, e.key, *listOfNotNull(e.track?.let { "gps:${it.startMs}" }).toTypedArray())
            ActivityHiddenStore.hide(context, e.key)
            try { SportRecognizer.forget(context, e.key) } catch (_: Exception) {}
            main.post { expanded.remove(e.key); maps.remove(e.key)?.release(); refresh() }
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
        /** FIT session values are stored with the session start as measured_at; one row per start time. */
        fun readBandSessions(db: android.database.sqlite.SQLiteDatabase): List<BandSession> {
            val byStart = LinkedHashMap<Long, MutableMap<String, Double>>()
            db.rawQuery(
                "SELECT measured_at_ms, metric, value FROM observations WHERE metric IN ('activity_duration','activity_avg_heart_rate','activity_max_heart_rate','activity_calories','activity_sport')",
                null
            ).use { c -> while (c.moveToNext()) byStart.getOrPut(c.getLong(0)) { HashMap() }[c.getString(1)] = c.getDouble(2) }
            return byStart.mapNotNull { (start, v) ->
                val d = v["activity_duration"] ?: return@mapNotNull null
                if (d <= 0) null else BandSession(start, d, v["activity_avg_heart_rate"], v["activity_max_heart_rate"], v["activity_calories"], v["activity_sport"]?.toInt())
            }
        }
    }
}

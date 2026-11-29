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

    private data class Loaded(val entry: ActivityEntry, val points: List<PositionPoint>, val suggestion: ActivityType?)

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
            return ActivityCatalog.merge(sessions, tracks, System.currentTimeMillis()).map { e ->
                val pts = e.track?.let { store.points(it.id) }.orEmpty()
                Loaded(e, pts, ActivityTypeSuggestion.suggest(pts))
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
        items.forEach { list.addView(card(it), LayoutParams(-1, -2).apply { bottomMargin = dp(10) }) }
    }

    private fun typeText(item: Loaded): String {
        val manual = manualType(item.entry)
        val band = FitSportType.of(item.entry.band?.sport)
        return when {
            manual != null -> context.getString(manual.label)
            band != null -> context.getString(band.label)
            item.suggestion != null -> context.getString(R.string.act_suggested, context.getString(item.suggestion.label))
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
        val header = TextView(context).apply {
            text = "${if (e.key in expanded) "−" else "+"}  $start\n${facts.joinToString(" · ")}"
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
            header.text = "${if (open) "−" else "+"}" + header.text.substring(1)
        }
        if (e.key in expanded) fillDetails(details, item, summary)
        box.addView(header); box.addView(details)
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
        details.addView(TextView(context).apply {
            text = context.getString(R.string.act_change_type); textSize = 14f; setTextColor(palette.accent); setTypeface(null, Typeface.BOLD)
            minHeight = dp(48); gravity = android.view.Gravity.CENTER_VERTICAL; isFocusable = true; isClickable = true
            setOnClickListener { pickType(item) }
        })
    }

    private fun pickType(item: Loaded) {
        val types = ActivityType.entries
        val current = manualType(item.entry) ?: FitSportType.of(item.entry.band?.sport) ?: item.suggestion ?: ActivityType.UNKNOWN
        AlertDialog.Builder(context)
            .setTitle(R.string.act_change_type)
            .setSingleChoiceItems(types.map { context.getString(it.label) }.toTypedArray(), types.indexOf(current)) { d, which ->
                ActivityTypeStore.set(context, item.entry.key, types[which]); d.dismiss(); refresh()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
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
    private fun manualType(e: ActivityEntry): ActivityType? =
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

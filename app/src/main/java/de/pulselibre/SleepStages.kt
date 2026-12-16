package de.pulselibre

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * Sleep stages from the band (FIT 275/0 `sleep_level`, canonical since #696). Owner decision 26.11.2026 for #329: show
 * WHEN the band reported which stage. A report closes an interval: its stage holds from the previous report up to the
 * report itself (checked against the vendor app's timeline of a real night on 06.12.2026: every interval matched this
 * way and was shifted by one report with the earlier "stage starts at the report" reading). Nothing is drawn before the
 * first report; no validated sleep duration is calculated. Profile codes: 0 unmeasurable, 1 awake, 2 light, 3 deep, 4 REM.
 */
internal object SleepStages {
    const val METRIC = "sleep_level"
    private val CARD_METRICS = setOf(
        METRIC, "heart_rate", "spo2", "respiration", "hrv_last_night_average", "skin_temperature_deviation"
    )
    private val CARD_MESSAGES = setOf(
        BandSleepAssessment.MSG_ASSESSMENT, BandSleepAssessment.MSG_WINDOW, BandSleepAssessment.MSG_RESTLESS
    )
    /** Eight days, so the card can step back through the last week of nights (#762). */
    const val WINDOW_MS = 8L * 24L * 3_600_000L

    /** Silence that separates two nights. */
    const val NIGHT_BREAK_MS = 4L * 3_600_000L

    const val AWAKE = 1; const val LIGHT = 2; const val DEEP = 3; const val REM = 4

    /** Legend and chart order, top to bottom (#762): awake, REM, light, deep. */
    val LEGEND_ORDER = listOf(AWAKE, REM, LIGHT, DEEP)

    /** Fixed stage colours (dark blue deep, light blue light, violet REM, magenta awake); rows and labels carry meaning too. */
    val COLORS: Map<Int, Int> = mapOf(DEEP to 0xFF1E3A8A.toInt(), LIGHT to 0xFF60A5FA.toInt(), REM to 0xFF8B5CF6.toInt(), AWAKE to 0xFFDB2777.toInt())

    data class Event(val atMs: Long, val code: Int)
    /** One reported stage from the previous report [startMs] until its own report [endMs) (half-open). */
    data class Segment(val startMs: Long, val endMs: Long, val code: Int)

    /**
     * Each stage report ends an interval that began with the previous report. Same timestamp twice: the later report
     * wins. Code 0 (unmeasurable) stays empty; the first report only opens the night, because no start of its stage
     * is reported. Equal neighbours are merged.
     */
    fun segments(events: List<Event>): List<Segment> {
        val dedup = events.sortedBy { it.atMs }.groupBy { it.atMs }.map { it.value.last() }
        val out = ArrayList<Segment>()
        for (i in 0 until dedup.size - 1) {
            val a = dedup[i]; val b = dedup[i + 1]
            if (b.code !in LEGEND_ORDER || b.atMs <= a.atMs) continue
            val prev = out.lastOrNull()
            if (prev != null && prev.code == b.code && prev.endMs == a.atMs) out[out.lastIndex] = prev.copy(endMs = b.atMs)
            else out.add(Segment(a.atMs, b.atMs, b.code))
        }
        return out
    }

    /** #1016: summed duration per stage from [segments]; stages without a segment are absent. */
    fun durationsMs(night: Night): Map<Int, Long> =
        segments(night.events).groupBy { it.code }.mapValues { (_, list) -> list.sumOf { it.endMs - it.startMs } }

    /** #1016: hours with one decimal in the user's locale, e.g. "2,3 h"; null duration (no stage data) gives "–". */
    fun formatHours(ms: Long?, locale: java.util.Locale): String =
        if (ms == null) "–" else String.format(locale, "%.1f h", ms / 3_600_000.0)

    /** All nights, oldest first: the events split at every silence longer than [NIGHT_BREAK_MS]. */
    fun nights(night: Night): List<Night> {
        val out = ArrayList<Night>(); var cur = ArrayList<Event>()
        for (e in night.events) {
            if (cur.isNotEmpty() && e.atMs - cur.last().atMs > NIGHT_BREAK_MS) { out.add(Night(cur)); cur = ArrayList() }
            cur.add(e)
        }
        if (cur.isNotEmpty()) out.add(Night(cur))
        return out
    }

    /** Night for a picked calendar day: the night ending that morning, else the one starting that evening; -1 if none. */
    fun indexForDay(nights: List<Night>, day: java.time.LocalDate, zone: java.time.ZoneId): Int {
        val byMorning = nights.indexOfLast { dates(it, zone)?.second == day }
        return if (byMorning >= 0) byMorning else nights.indexOfLast { dates(it, zone)?.first == day }
    }

    /** The newest night: the events after the last silence longer than [NIGHT_BREAK_MS]. */
    fun latestNight(night: Night): Night {
        val e = night.events
        var from = 0
        for (i in 1 until e.size) if (e[i].atMs - e[i - 1].atMs > NIGHT_BREAK_MS) from = i
        return Night(e.subList(from, e.size))
    }

    /** Calendar dates of the night: evening date to morning date; equal only for daytime sleep (nap after noon). */
    fun dates(night: Night, zone: java.time.ZoneId): Pair<java.time.LocalDate, java.time.LocalDate>? {
        val first = night.firstMs ?: return null
        val last = night.lastMs ?: return null
        val start = java.time.Instant.ofEpochMilli(first).atZone(zone)
        val end = java.time.Instant.ofEpochMilli(last).atZone(zone).toLocalDate()
        // A first report before noon belongs to the night that began the evening before (S10 28.11.: first report 00:57).
        val from = if (start.toLocalDate() == end && start.hour < 12) end.minusDays(1) else start.toLocalDate()
        return from to end
    }

    data class Night(val events: List<Event>) {
        val counts: Map<Int, Int> get() = events.groupingBy { it.code }.eachCount()
        val firstMs: Long? get() = events.firstOrNull()?.atMs
        val lastMs: Long? get() = events.lastOrNull()?.atMs
    }

    /** Keeps only profile codes 0–4 in time order; anything else is not a known stage and is not shown. */
    fun of(points: List<Triple<Long, Double, String>>): Night = Night(points.asSequence()
        .filter { it.third == "profile_code" && it.second.isFinite() && it.second == Math.floor(it.second) && it.second in 0.0..4.0 }
        .map { Event(it.first, it.second.toInt()) }.sortedBy { it.atMs }.toList())

    /** Read stages from the canonical FIT projection; the overview owns the refreshable display cache. */
    fun read(context: Context, now: Long = System.currentTimeMillis()): Night =
        CirqaDatabase(context).use { db ->
            db.ensureHistoricalStoreCopied()
            val unified = UnifiedMeasurements(db.writableDatabase)
            unified.refreshForRead()
            of(unified.points(MeasurementOrigin.BAND, METRIC, now - WINDOW_MS, now + 1))
        }

    fun invalidate() = SleepCardCache.invalidate()

    /** FIT import/replay uses the decoded projection and retained raw sleep messages after the SQLite commit. */
    fun invalidateIfChanged(metrics: Iterable<String>, globalMessages: Iterable<Int> = emptyList()) {
        if (metrics.any { it.lowercase() in CARD_METRICS } || globalMessages.any { it in CARD_MESSAGES }) invalidate()
    }
}

/**
 * Stage intervals as filled steps on a true time axis (#762): one row per stage (awake top, deep bottom), each interval
 * filled in its stage colour until the next report. Gaps stay empty; nothing is drawn after the last report.
 */
internal class SleepStageStripView(context: Context, private val night: SleepStages.Night, private val track: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    val segments = SleepStages.segments(night.events)

    override fun onDraw(canvas: Canvas) {
        val first = night.firstMs ?: return
        val last = night.lastMs ?: return
        val span = (last - first).coerceAtLeast(60_000L).toFloat()
        val pad = 6 * density
        val rows = SleepStages.LEGEND_ORDER.size
        val rowH = (height - 2 * pad) / rows
        paint.color = track; paint.strokeWidth = density; paint.style = Paint.Style.STROKE
        for (row in 0..rows) canvas.drawLine(pad, pad + rowH * row, width - pad, pad + rowH * row, paint)
        paint.style = Paint.Style.FILL
        fun x(t: Long) = pad + (width - 2 * pad) * ((t - first) / span)
        for (s in segments) {
            val row = SleepStages.LEGEND_ORDER.indexOf(s.code)
            paint.color = SleepStages.COLORS[s.code] ?: track
            // the bar reaches from its row down to the bottom, so the step height itself shows the stage
            canvas.drawRect(x(s.startMs), pad + rowH * row + density, maxOf(x(s.endMs), x(s.startMs) + density), height - pad, paint)
        }
    }
}

package de.pulselibre.activities

import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackSummary
import kotlin.math.abs

/**
 * #809: pace and elevation profile of one activity, derived on demand from the stored positions (nothing new stored).
 * Each profile has its own quality gate; null = not reliable enough, the section is not shown at all.
 * Gaps (GPS dropouts, pauses) stay gaps: a run of samples ends there, no line is drawn across.
 *
 * Thresholds (documented in docs/product/ACTIVITY_PROFILES.md):
 *  - fixes count only with accuracy ≤ 50 m (TrackSpeeds.precise); segments > 60 s apart or > 40 m/s are dropped
 *  - pace: ≥ 30 precise fixes, ≥ 3 min and ≥ 300 m moving, segments covering ≥ 50 % of the span, ≤ 10 % rejected jumps
 *  - moving = smoothed speed ≥ 0.5 m/s; slower is standstill (no pace drawn, counts to elapsed, not to moving time)
 *  - elevation: ≥ 30 fixes with altitude and accuracy ≤ 20 m, covering ≥ 70 % of the distance (≥ 500 m),
 *    median filter over 7 fixes, ascent/descent with 4 m hysteresis, residual noise (median |raw − filtered|) ≤ 8 m
 */
object ActivityProfiles {
    const val MOVING_MPS = 0.5
    const val ALT_ACCURACY_M = 20f
    const val ALT_HYSTERESIS_M = 4.0
    private const val MAX_SAMPLES = 400

    /** One drawn value; [run] changes at every gap so the chart does not connect across it. */
    data class Sample(val x: Double, val y: Double, val run: Int, val extra: Double = 0.0) {
        /** Pace: standing still – drawn as a line on the slow (lower) edge (owner 29.11.2026), not left out. */
        val stopped get() = y == STOPPED
    }
    const val STOPPED = Double.MAX_VALUE

    /** x = minutes since start, y = pace in seconds per km, extra = distance in km at that point. */
    data class Pace(val samples: List<Sample>, val avgPaceSPerKm: Double, val movingS: Long, val elapsedS: Long, val bestPaceSPerKm: Double?) {
        val averageSpeedKmh get() = ActivityProfiles.speedKmh(avgPaceSPerKm)
        val bestSpeedKmh get() = bestPaceSPerKm?.let(ActivityProfiles::speedKmh)

        /** Preserve the stop sentinel and run boundaries for the chart; only moving values change units. */
        fun speedSamples(): List<Sample> = samples.map { if (it.stopped) it else it.copy(y = ActivityProfiles.speedKmh(it.y)) }
    }

    /** Convert seconds per kilometre to kilometres per hour; standstill has zero speed. */
    fun speedKmh(secondsPerKm: Double): Double = if (secondsPerKm == STOPPED) 0.0 else 3600.0 / secondsPerKm

    /** x = km, y = metres. */
    data class Elevation(val samples: List<Sample>, val ascentM: Int, val descentM: Int, val maxM: Int, val minM: Int)

    fun pace(points: List<PositionPoint>): Pace? {
        val precise = TrackSpeeds.precise(points)
        if (precise.size < 30) return null
        val raw = TrackSpeeds.segments(points)
        val pairs = precise.zipWithNext().count { (a, b) -> b.timeMs > a.timeMs && b.timeMs - a.timeMs <= 60_000 }
        if (pairs == 0 || raw.size < pairs * 0.9) return null // dominated by jumps / outliers
        val segs = TrackSpeeds.smoothed(points)
        val span = (precise.last().timeMs - precise.first().timeMs) / 1000.0
        val covered = segs.sumOf { (it.to.timeMs - it.from.timeMs) / 1000.0 }
        if (span <= 0 || covered < span * 0.5) return null
        var movingS = 0.0; var movingM = 0.0
        val speeds = ArrayList<Double>()
        val all = ArrayList<Sample>()
        var run = 0; var lastTo = -1L; var distKm = 0.0
        val t0 = precise.first().timeMs
        for (s in segs) {
            val dt = (s.to.timeMs - s.from.timeMs) / 1000.0
            val d = PositionTrackSummary.haversine(s.from, s.to)
            distKm += d / 1000
            // owner 29.11.: a stretch without GPS (shop, building) is shown as standing still – a zero line, no empty gap
            if (lastTo >= 0 && s.from.timeMs != lastTo) {
                all += Sample((lastTo - t0) / 60_000.0, STOPPED, run, distKm)
                all += Sample((s.from.timeMs - t0) / 60_000.0, STOPPED, run, distKm)
            }
            lastTo = s.to.timeMs
            if (s.speedMps < MOVING_MPS) { all += Sample((s.to.timeMs - t0) / 60_000.0, STOPPED, run, distKm); continue }
            movingS += dt; movingM += d; speeds += s.speedMps
            all += Sample((s.to.timeMs - t0) / 60_000.0, 1000.0 / s.speedMps, run, distKm)
        }
        if (movingS < 180 || movingM < 300) return null
        val sorted = speeds.sorted()
        val best = if (sorted.size >= 20) 1000.0 / sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.size - 1)] else null
        return Pace(thin(all), movingS / (movingM / 1000), movingS.toLong(), span.toLong(), best)
    }

    fun elevation(points: List<PositionPoint>): Elevation? {
        val precise = TrackSpeeds.precise(points)
        if (precise.size < 30) return null
        val totalKm = precise.zipWithNext().sumOf { (a, b) -> PositionTrackSummary.haversine(a, b) } / 1000
        if (totalKm < 0.5) return null
        // distance along the whole precise track, altitude only from good fixes with a plausible value
        var km = 0.0
        val withAlt = ArrayList<Pair<Double, PositionPoint>>()
        precise.forEachIndexed { i, p ->
            if (i > 0) km += PositionTrackSummary.haversine(precise[i - 1], p) / 1000
            val alt = p.altitudeMeters
            // owner 29.11.: standing still adds no distance, but the GPS height keeps drifting – only take a height after
            // moving on at least 10 m, otherwise the drift shows as a vertical drop at one point of the profile
            if (alt != null && alt.isFinite() && alt in -450.0..9000.0 && (p.accuracyMeters ?: 99f) <= ALT_ACCURACY_M &&
                (withAlt.isEmpty() || km - withAlt.last().first >= 0.010)) withAlt += km to p
        }
        if (withAlt.size < 30) return null
        val coverKm = withAlt.zipWithNext().sumOf { (a, b) -> if (b.first - a.first <= 0.2 && b.second.timeMs - a.second.timeMs <= 60_000) b.first - a.first else 0.0 }
        if (coverKm < totalKm * 0.7) return null
        val alts = withAlt.map { it.second.altitudeMeters!! }
        // median over 15 heights; at both ends the window stays full (unsettled GPS heights at start/end are removed too)
        val window = minOf(15, alts.size)
        val filtered = alts.indices.map { i ->
            val start = (i - window / 2).coerceIn(0, alts.size - window)
            alts.subList(start, start + window).sorted().let { it[it.size / 2] } }
        val noise = alts.indices.map { abs(alts[it] - filtered[it]) }.sorted().let { it[it.size / 2] }
        if (noise > 8.0) return null
        val (up, down) = climb(filtered)
        // owner 29.11.2026: no gaps in the height – without a value (shop, tunnel) the last height holds until the next one
        val samples = ArrayList<Sample>()
        withAlt.indices.forEach { i ->
            if (i > 0) { val (k0, p0) = withAlt[i - 1]; val (k1, p1) = withAlt[i]
                if (k1 - k0 > 0.2 || p1.timeMs - p0.timeMs > 60_000) samples += Sample(k1, filtered[i - 1], 0) }
            samples += Sample(withAlt[i].first, filtered[i], 0)
        }
        return Elevation(thin(samples), up.toInt(), down.toInt(), filtered.max().toInt(), filtered.min().toInt())
    }

    /**
     * Ascent/descent with a [ALT_HYSTERESIS_M] dead band that follows the extremes: while climbing the reference moves up
     * with every new high, while descending down with every new low; a turn counts once it exceeds the band. So
     * ascent − descent matches the start-to-end difference within one band (owner 29.11.: a 6 m climb was lost).
     */
    internal fun climb(f: List<Double>, band: Double = ALT_HYSTERESIS_M): Pair<Double, Double> {
        var up = 0.0; var down = 0.0; var trend = 0
        var lo = f.first(); var hi = f.first(); var ref = f.first()
        for (h in f) when {
            trend == 0 -> { lo = minOf(lo, h); hi = maxOf(hi, h)
                if (h - lo >= band) { up += h - lo; ref = h; trend = 1 } else if (hi - h >= band) { down += hi - h; ref = h; trend = -1 } }
            trend > 0 -> if (h > ref) { up += h - ref; ref = h } else if (ref - h >= band) { down += ref - h; ref = h; trend = -1 }
            else -> if (h < ref) { down += ref - h; ref = h } else if (h - ref >= band) { up += h - ref; ref = h; trend = 1 }
        }
        return up to down
    }

    /** Keeps long activities light: averages neighbours inside one run down to about [MAX_SAMPLES] values. */
    internal fun thin(s: List<Sample>): List<Sample> {
        if (s.size <= MAX_SAMPLES) return s
        val step = (s.size + MAX_SAMPLES - 1) / MAX_SAMPLES
        return s.groupBy { it.run }.values.flatMap { r -> r.chunked(step).map { c ->
            val moving = c.filterNot { it.stopped }
            Sample(c.map { it.x }.average(), if (moving.isEmpty()) STOPPED else moving.map { it.y }.average(), c[0].run, c.last().extra) } }
    }
}

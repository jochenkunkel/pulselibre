package de.pulselibre.activities

import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackSummary

/** Speed between two consecutive precise fixes (#792); coarse fixes and implausible jumps are left out, not smoothed. */
data class TrackSegment(val from: PositionPoint, val to: PositionPoint, val speedMps: Double)

object TrackSpeeds {
    const val MAX_PLAUSIBLE_MPS = 40.0

    fun precise(points: List<PositionPoint>): List<PositionPoint> = points.sortedBy { it.timeMs }
        .filter { a -> a.accuracyMeters.let { it != null && it <= PositionTrackSummary.MAX_DISTANCE_ACCURACY_M } } // #803/5: unknown is not precise

    /** Window for the colour speed: GPS jitter at 5-s fixes makes single segments flicker between slow and fast. */
    const val SMOOTH_WINDOW_MS = 30_000L

    fun segments(points: List<PositionPoint>): List<TrackSegment> = precise(points).zipWithNext().mapNotNull { (a, b) ->
        val dt = (b.timeMs - a.timeMs) / 1000.0
        if (dt <= 0 || dt > 60) return@mapNotNull null
        val v = PositionTrackSummary.haversine(a, b) / dt
        if (v > MAX_PLAUSIBLE_MPS) null else TrackSegment(a, b, v)
    }

    /** Each segment gets distance/time over the segments within ±[SMOOTH_WINDOW_MS]/2 of it (no invented values). */
    fun smoothed(points: List<PositionPoint>): List<TrackSegment> {
        val raw = segments(points)
        if (raw.isEmpty()) return raw
        val half = SMOOTH_WINDOW_MS / 2
        var lo = 0; var hi = 0; var dist = 0.0; var time = 0.0
        fun d(s: TrackSegment) = s.speedMps * (s.to.timeMs - s.from.timeMs) / 1000.0
        fun t(s: TrackSegment) = (s.to.timeMs - s.from.timeMs) / 1000.0
        return raw.map { seg ->
            val mid = (seg.from.timeMs + seg.to.timeMs) / 2
            while (hi < raw.size && raw[hi].from.timeMs <= mid + half) { dist += d(raw[hi]); time += t(raw[hi]); hi++ }
            while (lo < hi && raw[lo].to.timeMs < mid - half) { dist -= d(raw[lo]); time -= t(raw[lo]); lo++ }
            seg.copy(speedMps = if (time > 0) dist / time else seg.speedMps)
        }
    }

    /** Colour scale bounds: 5th..95th percentile so single outliers do not flatten the colours; null = single colour. */
    fun scale(segments: List<TrackSegment>): Pair<Double, Double>? {
        if (segments.size < 10) return null
        val s = segments.map { it.speedMps }.sorted()
        val lo = s[(s.size * 0.05).toInt()]
        val hi = s[(s.size * 0.95).toInt().coerceAtMost(s.size - 1)]
        return if (hi - lo < 0.2) null else lo to hi
    }

    /** Blue -> cyan -> green -> yellow -> orange -> red for slow -> fast. */
    private val STOPS = intArrayOf(0xFF2F6BFF.toInt(), 0xFF00BCD4.toInt(), 0xFF2EBD59.toInt(), 0xFFF2C200.toInt(), 0xFFFF8A00.toInt(), 0xFFE53935.toInt())

    fun color(speed: Double, scale: Pair<Double, Double>): Int {
        val t = ((speed - scale.first) / (scale.second - scale.first)).coerceIn(0.0, 1.0) * (STOPS.size - 1)
        val i = t.toInt().coerceAtMost(STOPS.size - 2)
        return mix(STOPS[i], STOPS[i + 1], t - i)
    }

    fun stopColors(): IntArray = STOPS.copyOf()

    private fun mix(a: Int, b: Int, f: Double): Int {
        fun ch(c: Int, s: Int) = (c shr s) and 0xFF
        fun m(s: Int) = (ch(a, s) + (ch(b, s) - ch(a, s)) * f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (m(16) shl 16) or (m(8) shl 8) or m(0)
    }
}

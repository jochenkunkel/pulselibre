package de.pulselibre.activities

import de.pulselibre.positiontracking.PositionSession

/** One band activity as the FIT session reports it (#792); measured_at of the session values is its start. */
data class BandSession(
    val startMs: Long,
    val durationSeconds: Double,
    val avgHeartRate: Double? = null,
    val maxHeartRate: Double? = null,
    val calories: Double? = null,
    /** FIT `sport` code of the session, when the band wrote one. */
    val sport: Int? = null,
    /** #875 K6: session 18/9, 18/8, 18/124 and 18/24 as written by the band (profile 21.223.0). */
    val distanceMeters: Double? = null,
    val timerSeconds: Double? = null,
    val avgSpeedMps: Double? = null,
    val trainingEffect: Double? = null
) {
    val endMs: Long get() = startMs + (durationSeconds * 1000).toLong()
}

/** One entry of the activities tab: a band session, a phone track, or both when they clearly belong together. */
data class ActivityEntry(val band: BandSession?, val track: PositionSession?) {
    val startMs: Long get() = band?.startMs ?: track!!.startMs
    val endMs: Long? get() = band?.endMs ?: track?.endMs
    /** Stable across restarts and re-imports: band start time, or the track start for phone-only entries. */
    val key: String get() = band?.let { "band:${it.startMs}" } ?: "gps:${track!!.startMs}"
}

object ActivityCatalog {
    /** Owner 11.12.2026: activities under one minute (accidental band starts) are hidden by default, never deleted. */
    const val SHORT_MS = 60_000L

    /** Finished entries shorter than [SHORT_MS]; a running track (no end yet) is never short. */
    fun isShort(e: ActivityEntry): Boolean = e.endMs?.let { it - e.startMs < SHORT_MS } ?: false

    /** A track belongs to a session only if most of the shorter one overlaps; nothing is merged on a guess. */
    const val MIN_OVERLAP = 0.5

    fun overlapShare(aStart: Long, aEnd: Long, bStart: Long, bEnd: Long): Double {
        val shorter = minOf(aEnd - aStart, bEnd - bStart)
        if (shorter <= 0) return 0.0
        val overlap = minOf(aEnd, bEnd) - maxOf(aStart, bStart)
        return if (overlap <= 0) 0.0 else overlap.toDouble() / shorter
    }

    /** Newest first; each track joins at most one session (the best overlap), each session at most one track. */
    fun merge(sessions: List<BandSession>, tracks: List<PositionSession>, nowMs: Long): List<ActivityEntry> {
        val freeTracks = tracks.toMutableList()
        val entries = sessions.distinctBy { it.startMs }.map { s ->
            val best = freeTracks.map { t -> t to overlapShare(s.startMs, s.endMs, t.startMs, t.endMs ?: nowMs) }
                .filter { it.second >= MIN_OVERLAP }.maxByOrNull { it.second }?.first
            if (best != null) freeTracks.remove(best)
            ActivityEntry(s, best)
        } + freeTracks.map { ActivityEntry(null, it) }
        return entries.sortedByDescending { it.startMs }
    }
}

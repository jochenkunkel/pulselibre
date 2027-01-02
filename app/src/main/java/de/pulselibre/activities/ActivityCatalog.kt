package de.pulselibre.activities

import de.pulselibre.positiontracking.PositionSession

/**
 * One band activity as the FIT session reports it (#792); measured_at of the session values is its start.
 *
 * [durationSeconds] is the elapsed session time (FIT session 18/7 `total_elapsed_time`). It is used for the
 * session span (laps, timeline overlap) and must not be interpreted as moving duration. [movingSeconds] is the
 * explicit FIT session 18/59 `total_moving_time`, kept separate and null when not reliably reported.
 * [calories] is FIT session 18/11 `total_calories` (total energy), never active calories.
 * [timerSeconds] is the timer-running time (18/8), also not automatically moving time.
 */
data class BandSession(
    val startMs: Long,
    /** Elapsed session duration in seconds (NOT moving time). */
    val durationSeconds: Double,
    val avgHeartRate: Double? = null,
    val maxHeartRate: Double? = null,
    /** FIT session total calories (never active calories). */
    val calories: Double? = null,
    /** FIT `sport` code of the session, when the band wrote one. */
    val sport: Int? = null,
    /** #875 K6: session 18/9 distance and related fields as written by the band (profile 21.223.0). */
    val distanceMeters: Double? = null,
    val timerSeconds: Double? = null,
    val avgSpeedMps: Double? = null,
    val trainingEffect: Double? = null,
    /** #875 K7: further session 18 values by stored metric key (profile 21.223.0), as written by the band. */
    val extras: Map<String, Double> = emptyMap(),
    /** #875 K7: the band's laps (`lap` 19) inside this session, oldest first. */
    val laps: List<BandLap> = emptyList(),
    /** Stable source device id from the canonical observation provenance; blank for legacy/test construction. */
    val sourceDeviceId: String = "",
    /** Stable session record id (e.g. FIT source hash and record ordinal); blank for legacy/test construction. */
    val sourceRecordId: String = "",
    /** FIT 18/59 total moving time in seconds; null when not reliably reported (never fallback to elapsed time). */
    val movingSeconds: Double? = null,
    /**
     * #1419: original start of the stored record when this is a corrected presentation copy. The stable session key
     * and preference keys stay bound to the original identity; never set this on stored rows.
     */
    val identityStartMs: Long? = null,
) {
    /** Source FIT SHA-256 when [sourceRecordId] uses the canonical `sha:ordinal` form; null for legacy/unknown. */
    val sourceSha256: String?
        get() = sourceRecordId.substringBefore(':', "").takeIf { candidate ->
            candidate.length == 64 && candidate.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        }
    val endMs: Long get() = startMs + (durationSeconds * 1000).toLong()
    val elapsedSeconds: Double get() = durationSeconds
    /** Stable versioned identity key; legacy constructed sessions without source ids keep the historical start-time key. */
    val sessionKey: String
        get() {
            val identityStart = identityStartMs ?: startMs
            return if (sourceDeviceId.isNotBlank() || sourceRecordId.isNotBlank()) {
                ActivityKeys.sourceKey(identityStart, sourceDeviceId, sourceRecordId)
            } else ActivityKeys.legacyBandKey(identityStart)
        }
    /** Historical preference key retained for forward-only lookup of old hidden/type/saved entries. */
    val legacyKey: String get() = ActivityKeys.legacyBandKey(identityStartMs ?: startMs)
    /** Portable/lookup keys in priority order: canonical v2, pre-v2 raw alias, legacy start-time key. */
    val preferenceKeys: List<String> get() = ActivityKeys.preferenceKeys(this)
}

/**
 * #875 K7: one lap as the band wrote it; [atMs] is the lap message's timestamp, values by stored metric key.
 * [deviceId]/[sourceSha256] carry the stored source provenance when present; legacy/synthetic laps leave them blank.
 */
data class BandLap(
    val atMs: Long,
    val values: Map<String, Double>,
    val deviceId: String = "",
    val sourceSha256: String? = null,
)

object BandLaps {
    /** Laps written up to this long after a session's end still belong to it (the band closes lap and session together). */
    const val END_SLACK_MS = 5_000L

    /**
     * Each lap goes to the session whose [start, end + slack] contains it and whose source device/file provenance
     * matches; laps outside every session, from another device or from a different FIT file stay unattributed
     * instead of being attached to the wrong same-start/overlapping session.
     */
    fun assign(sessions: List<BandSession>, laps: List<BandLap>): List<BandSession> = sessions.map { s ->
        val mine = laps.filter { lap ->
            lap.atMs >= s.startMs && lap.atMs <= s.endMs + END_SLACK_MS &&
                (lap.deviceId.isBlank() || s.sourceDeviceId.isBlank() || lap.deviceId == s.sourceDeviceId) &&
                (lap.sourceSha256.isNullOrBlank() || s.sourceSha256.isNullOrBlank() || lap.sourceSha256 == s.sourceSha256)
        }.sortedBy { it.atMs }
        if (mine.isEmpty()) s else s.copy(laps = mine)
    }
}

/** One entry of the activities tab: a band session, a phone track, or both when they clearly belong together. */
data class ActivityEntry(
    val band: BandSession?,
    val track: PositionSession?,
    /** Original track start when [track] is a corrected presentation copy; keeps the track key stable (#1419). */
    val originalStartMs: Long? = null,
) {
    val startMs: Long get() = band?.startMs ?: track!!.startMs
    val endMs: Long? get() = band?.endMs ?: track?.endMs
    /**
     * Stable across restarts and re-imports: for band sessions the source-qualified session key (falling back
     * to the historical start-time key for legacy sessions without source ids), or the track start for phone-only entries.
     */
    val key: String get() = band?.sessionKey ?: ActivityKeys.trackKey(originalStartMs ?: track!!.startMs)
    /** Historical start-time key used by pre-G8.3 activity preferences. */
    val legacyKey: String get() = ActivityKeys.legacyBandKey(band?.identityStartMs ?: originalStartMs ?: startMs)
    /** Preference lookup aliases (canonical, pre-v2 raw, legacy) for band entries or the track key. */
    val preferenceKeys: List<String> get() = ActivityKeys.preferenceKeys(this)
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
        val entries = sessions.distinctBy { it.sessionKey }.map { s ->
            val best = freeTracks.map { t -> t to overlapShare(s.startMs, s.endMs, t.startMs, t.endMs ?: nowMs) }
                .filter { it.second >= MIN_OVERLAP }.maxByOrNull { it.second }?.first
            if (best != null) freeTracks.remove(best)
            ActivityEntry(s, best)
        } + freeTracks.map { ActivityEntry(null, it) }
        return entries.sortedByDescending { it.startMs }
    }
}

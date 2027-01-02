package de.pulselibre.activities

import android.content.Context
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionSession
import kotlin.math.roundToLong

/** Applies stored, non-destructive corrections to read models; raw archive/observation rows are never changed. */
internal object ActivityEditApplication {
    fun applyToLoad(context: Context, result: ActivityLoadResult): ActivityLoadResult {
        if (result.entries.isEmpty()) return result
        val stored = ActivityEditStore.all(context)
        if (stored.isEmpty()) return result
        val entries = ArrayList<ActivityEntry>(result.entries.size)
        val pointsByKey = HashMap(result.pointsByKey)
        val profilesByKey = HashMap(result.profilesByKey)
        val applied = LinkedHashMap<String, ActivityEditWindow>()
        for (entry in result.entries) {
            val originalEnd = entry.endMs
            val correction = stored[entry.key]?.takeIf {
                it.originalStartMs == entry.startMs && originalEnd != null && originalEnd > entry.startMs
            }
            if (correction == null) {
                entries += entry
                continue
            }
            val rawPoints = result.pointsByKey[entry.key].orEmpty()
            val summary = recomputeSummary(context, entry, rawPoints, correction) ?: correction.summary
            val corrected = applyToEntry(entry, correction, summary)
            entries += corrected
            applied[entry.key] = correction.copy(summary = summary)
            if (entry.track != null) {
                pointsByKey[entry.key] = rawPoints.filter { it.timeMs in correction.startMs..correction.endMs }
            }
            val profileKey = entry.band?.sessionKey
            if (profileKey != null) {
                profilesByKey[profileKey] = filterProfiles(profilesByKey[profileKey], entry.startMs, correction)
            }
        }
        return result.copy(
            entries = entries,
            pointsByKey = pointsByKey,
            profilesByKey = profilesByKey,
            correctionsByKey = applied,
        )
    }

    fun applyToBands(context: Context, bands: List<BandSession>): List<BandSession> {
        if (bands.isEmpty()) return bands
        val stored = ActivityEditStore.all(context)
        if (stored.isEmpty()) return bands
        return bands.map { band ->
            val correction = stored[band.sessionKey]?.takeIf { it.originalStartMs == band.startMs && band.endMs > band.startMs }
                ?: return@map band
            if (!correction.edited) return@map band
            val summary = correction.summary ?: runCatching {
                val dataset = ActivityEditDataLoader.load(context, ActivityEntry(band, null), emptyList(), correction.startMs, correction.endMs)
                ActivityEditEngine.preview(dataset, correction.startMs, correction.endMs).summary
            }.getOrNull()
            correctedBand(band, correction, summary)
        }
    }

    fun applyToEntry(entry: ActivityEntry, correction: ActivityEditWindow, summary: ActivityEditSummary?): ActivityEntry {
        val band = entry.band?.let { correctedBand(it, correction, summary) }
        val track = entry.track?.let { t ->
            PositionSession(t.id, correction.startMs, correction.endMs, t.label)
        }
        val original = entry.originalStartMs ?: entry.startMs
        return ActivityEntry(band, track, originalStartMs = original)
    }

    fun correctedBand(original: BandSession, correction: ActivityEditWindow, summary: ActivityEditSummary?): BandSession {
        val extras = LinkedHashMap<String, Double>()
        summary?.ascentMeters?.let { extras["activity_total_ascent"] = it }
        summary?.descentMeters?.let { extras["activity_total_descent"] = it }
        summary?.maxSpeedMps?.let { extras["activity_max_speed"] = it }
        summary?.minAltitudeMeters?.let { extras["activity_min_altitude"] = it }
        summary?.maxAltitudeMeters?.let { extras["activity_max_altitude"] = it }
        summary?.avgSpo2?.let { extras["activity_avg_spo2"] = it }
        summary?.avgRespiration?.let { extras["activity_avg_respiration_rate"] = it }
        return original.copy(
            startMs = correction.startMs,
            durationSeconds = correction.durationMs / 1000.0,
            avgHeartRate = summary?.avgHeartRate,
            maxHeartRate = summary?.maxHeartRate,
            calories = null,
            distanceMeters = summary?.distanceMeters,
            timerSeconds = null,
            avgSpeedMps = summary?.avgSpeedMps,
            trainingEffect = null,
            extras = extras,
            laps = original.laps.filter { it.atMs in correction.startMs..correction.endMs },
            movingSeconds = summary?.movingSeconds,
            identityStartMs = original.identityStartMs ?: original.startMs,
        )
    }

    private fun recomputeSummary(
        context: Context,
        entry: ActivityEntry,
        points: List<PositionPoint>,
        correction: ActivityEditWindow,
    ): ActivityEditSummary? = runCatching {
        val dataset = ActivityEditDataLoader.load(context, entry, points, correction.startMs, correction.endMs)
        ActivityEditEngine.preview(dataset, correction.startMs, correction.endMs).summary
    }.getOrNull()

    private fun filterProfiles(
        samples: ActivityProfileSamples?,
        originalStartMs: Long,
        correction: ActivityEditWindow,
    ): ActivityProfileSamples? {
        if (samples == null) return null
        fun adjust(points: List<ActivityMultiProfile.Point>): List<ActivityMultiProfile.Point> =
            points.mapNotNull { point ->
                val absMs = originalStartMs + (point.minute * 60_000.0).roundToLong()
                if (absMs !in correction.startMs..correction.endMs) null
                else point.copy(minute = (absMs - correction.startMs) / 60_000.0)
            }
        return ActivityProfileSamples(adjust(samples.heart), adjust(samples.oxygen))
    }

    fun overlaps(
        key: String,
        startMs: Long,
        endMs: Long,
        entries: List<ActivityEntry>,
    ): List<ActivityEditRange> = entries.mapNotNull { entry ->
        if (entry.key == key) return@mapNotNull null
        val end = entry.endMs ?: return@mapNotNull null
        ActivityEditRange(entry.key, entry.startMs, end)
    }.let { ActivityEditEngine.overlaps(startMs, endMs, it) }
}

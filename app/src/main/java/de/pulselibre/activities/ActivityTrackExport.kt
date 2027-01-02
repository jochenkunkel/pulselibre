package de.pulselibre.activities

import android.content.Context
import de.pulselibre.R
import de.pulselibre.positiontracking.PositionGeoJson
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionSession
import de.pulselibre.positiontracking.PositionTrackHealthReader
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * #1419 / B3: GeoJSON export of stored position tracks with explicit handling of non-destructive activity edits.
 *
 * Original track rows and points are never rewritten. For an edited activity with stored GPS points in the selected
 * window the edited range is offered as its own export item (stored points only, no invented points/times), and the
 * untouched original track is offered as a separately and clearly labelled item ("Original track (not trimmed)").
 * If no stored point falls into the edited range (or the assignment is ambiguous), only the unchanged original track
 * is offered and explicitly labelled; no points or times are synthesized and no raw fallback happens silently.
 */
internal object ActivityTrackExport {
    data class Selection(
        val trackId: Long,
        val edited: Boolean = false,
        val activityKey: String? = null,
        /** True when the picker selection is the unchanged original track of an edited activity. */
        val originalLabeled: Boolean = false,
    )

    data class Item(
        val session: PositionSession,
        val points: List<PositionPoint>,
        val edited: Boolean,
        val activityKey: String?,
        val showOriginalLabel: Boolean,
        /** Only used by deterministic picker test seams that supply a count without materialising points. */
        val displayCount: Int? = null,
    )

    data class Resolved(
        val session: PositionSession,
        val points: List<PositionPoint>,
        val edited: Boolean,
        val originalLabeled: Boolean,
        val originalStartMs: Long? = null,
        val originalEndMs: Long? = null,
    )

    fun catalog(context: Context): List<Item> {
        val rawTracks = ActivityRepository.positionTracks(context).filter { it.endMs != null }
        if (rawTracks.isEmpty()) return emptyList()
        // A failure here must fail the picker load instead of silently presenting unlabelled raw tracks as if no
        // correction existed.
        val loaded = ActivityRepository.load(context)
        val entriesByTrackId = HashMap<Long, MutableList<ActivityEntry>>()
        for (entry in loaded.entries) {
            val track = entry.track ?: continue
            entriesByTrackId.getOrPut(track.id) { ArrayList() } += entry
        }
        val pointsCache = HashMap<Long, List<PositionPoint>>()
        fun rawPointsOf(trackId: Long): List<PositionPoint> =
            pointsCache.getOrPut(trackId) { ActivityRepository.points(context, trackId) }

        val result = ArrayList<Item>()
        val seen = HashSet<Long>()
        for (raw in rawTracks) {
            if (!seen.add(raw.id)) continue
            val candidates = entriesByTrackId[raw.id].orEmpty()
            val entry = candidates.singleOrNull()
            val correction = entry?.let { loaded.correctionsByKey[it.key] }?.takeIf { it.edited }
            val correctedTrack = entry?.track
            if (entry != null && correctedTrack != null && correction != null) {
                val correctedPoints = loaded.pointsByKey[entry.key].orEmpty()
                if (correctedPoints.isNotEmpty()) {
                    result += Item(
                        session = correctedTrack,
                        points = correctedPoints,
                        edited = true,
                        activityKey = entry.key,
                        showOriginalLabel = false,
                    )
                }
                result += Item(
                    session = raw,
                    points = rawPointsOf(raw.id),
                    edited = false,
                    activityKey = entry.key,
                    showOriginalLabel = true,
                )
            } else {
                // Ambiguous track-to-activity assignment for an edited activity: offer the raw track clearly labelled.
                val ambiguousEdited = candidates.size > 1 &&
                    candidates.any { loaded.correctionsByKey[it.key]?.edited == true }
                result += Item(
                    session = raw,
                    points = rawPointsOf(raw.id),
                    edited = false,
                    activityKey = entry?.key ?: candidates.firstOrNull()?.key,
                    showOriginalLabel = ambiguousEdited,
                )
            }
        }
        return result
    }

    fun resolve(context: Context, selection: Selection): Resolved? {
        if (selection.edited) {
            val key = selection.activityKey ?: return null
            val loaded = runCatching { ActivityRepository.load(context) }.getOrNull() ?: return null
            val correction = loaded.correctionsByKey[key]?.takeIf { it.edited } ?: return null
            val entry = loaded.entries.firstOrNull { it.key == key && it.track?.id == selection.trackId } ?: return null
            val points = loaded.pointsByKey[key].orEmpty()
            if (points.isEmpty()) return null
            if (points.any { it.timeMs !in correction.startMs..correction.endMs }) return null
            val track = entry.track ?: return null
            return Resolved(
                track, points.sortedBy { it.timeMs }, edited = true, originalLabeled = false,
                originalStartMs = correction.originalStartMs, originalEndMs = correction.originalEndMs,
            )
        }
        val session = runCatching {
            ActivityRepository.positionTracks(context).firstOrNull { it.id == selection.trackId }
        }.getOrNull() ?: return null
        val points = runCatching { ActivityRepository.points(context, selection.trackId) }.getOrDefault(emptyList())
        return Resolved(session, points, edited = false, originalLabeled = selection.originalLabeled)
    }

    fun export(context: Context, selection: Selection): String? {
        val resolved = resolve(context, selection) ?: return null
        val health = PositionTrackHealthReader(context).read(resolved.session)
        return PositionGeoJson.export(
            resolved.session, resolved.points, health,
            edited = resolved.edited,
            originalStartMs = resolved.originalStartMs,
            originalEndMs = resolved.originalEndMs,
        )
    }

    fun label(context: Context, item: Item, zone: ZoneId = ZoneId.systemDefault()): String {
        val locale = context.resources.configuration.locales[0]
        val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).withZone(zone)
        val time = DateTimeFormatter.ofPattern("HH:mm", locale).withZone(zone)
        val count = item.displayCount ?: item.points.size
        val start = date.format(Instant.ofEpochMilli(item.session.startMs)) + " " +
            time.format(Instant.ofEpochMilli(item.session.startMs))
        val end = time.format(Instant.ofEpochMilli(item.session.endMs ?: item.session.startMs))
        return when {
            item.edited -> context.getString(R.string.pos_track_item_edited, start, end, count)
            item.showOriginalLabel -> context.getString(R.string.pos_track_item_original, start, end, count)
            else -> context.getString(R.string.pos_track_item, start, end, count)
        }
    }
}

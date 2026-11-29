package de.pulselibre.activities

import android.content.Context
import de.pulselibre.R
import de.pulselibre.positiontracking.PositionPoint

/** Activity types the user can pick (#792). Stored by name; never derived from FIT raw values. */
enum class ActivityType(val label: Int) {
    UNKNOWN(R.string.act_type_unknown), WALKING(R.string.act_type_walking), RUNNING(R.string.act_type_running),
    CYCLING(R.string.act_type_cycling), HIKING(R.string.act_type_hiking), SWIMMING(R.string.act_type_swimming),
    OTHER(R.string.act_type_other)
}

/** FIT profile `sport` codes the band writes into its session (#792); unknown or generic codes stay unknown. */
object FitSportType {
    fun of(sport: Int?): ActivityType? = when (sport) {
        1 -> ActivityType.RUNNING
        2 -> ActivityType.CYCLING
        5 -> ActivityType.SWIMMING
        11 -> ActivityType.WALKING
        17 -> ActivityType.HIKING
        // 0 generic, 10 training (the CIRQA stores its walks as 10/130): no specific sport – the track decides
        null, 0, 10, 255 -> null
        else -> ActivityType.OTHER
    }
}

/** The user's own classification; it wins over any suggestion and survives restarts and re-imports. */
object ActivityTypeStore {
    private const val PREFS = "activity_types"
    fun get(c: Context, key: String): ActivityType? =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null)?.let { n -> ActivityType.entries.firstOrNull { it.name == n } }
    fun set(c: Context, key: String, type: ActivityType) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, type.name).apply()
    }
    fun remove(c: Context, vararg keys: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply { keys.forEach { remove(it) } }.apply()
    }
}

/** #792: activities the user deleted from the list. Band health values stay stored; only the entry is hidden. */
object ActivityHiddenStore {
    const val PREFS = "activity_hidden"
    fun isHidden(c: Context, key: String) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(key, false)
    fun hide(c: Context, key: String) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(key, true).apply() }
}

/**
 * Suggestion from the phone track (owner 29.11.2026): moving speeds of precise, smoothed segments (standing still is left
 * out). Walking: typical pace ≤ 6.5 km/h and brisk parts ≤ 8 km/h; hiking: walking pace with ≥ 150 m climb; running:
 * typical pace 6.5–16 km/h without fast stretches; cycling: brisk parts > 20 km/h or a typical pace above running.
 * Always shown as a suggestion; too little data -> none.
 */
object ActivityTypeSuggestion {
    const val MIN_POINTS = 20
    const val MOVING_MPS = 0.5          // below: standing
    const val WALK_TYPICAL_MPS = 1.8    // 6.5 km/h
    const val WALK_BRISK_MPS = 2.25     // 8.1 km/h
    const val RUN_TYPICAL_MPS = 4.45    // 16 km/h
    const val BIKE_BRISK_MPS = 5.6      // 20 km/h
    const val HIKE_CLIMB_M = 150.0

    data class Features(val typical: Double, val brisk: Double, val climbM: Double)

    fun features(points: List<PositionPoint>): Features? {
        val moving = TrackSpeeds.smoothed(points).map { it.speedMps }.filter { it >= MOVING_MPS }.sorted()
        if (moving.size < MIN_POINTS) return null
        val typical = moving[moving.size / 2]
        val brisk = moving[(moving.size * 0.9).toInt().coerceAtMost(moving.size - 1)]
        val alt = TrackSpeeds.precise(points).mapNotNull { it.altitudeMeters }
        val climb = alt.zipWithNext { a, b -> (b - a).coerceAtLeast(0.0) }.filter { it < 30 }.sum()
        return Features(typical, brisk, climb)
    }

    fun suggest(points: List<PositionPoint>): ActivityType? {
        val f = features(points) ?: return null
        return when {
            f.brisk > BIKE_BRISK_MPS || f.typical > RUN_TYPICAL_MPS -> ActivityType.CYCLING
            f.typical <= WALK_TYPICAL_MPS && f.brisk <= WALK_BRISK_MPS ->
                if (f.climbM >= HIKE_CLIMB_M) ActivityType.HIKING else ActivityType.WALKING
            f.typical <= WALK_TYPICAL_MPS -> ActivityType.WALKING // brisk walking with short faster stretches
            else -> ActivityType.RUNNING
        }
    }
}

/**
 * #792 (owner 29.11.): activities saved for analyses and training progress. A snapshot of the key values is kept, so the
 * record stays stable even if band data change later; saved entries cannot be deleted until unsaved. Backed up.
 */
object ActivitySavedStore {
    const val PREFS = "activity_saved"
    fun isSaved(c: Context, key: String) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(key)
    fun save(c: Context, key: String, snapshotJson: String) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, snapshotJson).apply() }
    fun unsave(c: Context, key: String) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(key).apply() }
    fun all(c: Context): Map<String, String> = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
}

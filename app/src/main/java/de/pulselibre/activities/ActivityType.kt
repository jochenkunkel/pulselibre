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
        null, 0, 255 -> null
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
 * Cautious suggestion from the phone track only: median speed of precise fixes. Walking and running are told apart
 * by speed as a hint, never as a fact; cycling, hiking and swimming are not guessed. Too little data -> no suggestion.
 */
object ActivityTypeSuggestion {
    const val MIN_POINTS = 20
    const val WALK_MAX_MPS = 2.0   // 7.2 km/h
    const val RUN_MAX_MPS = 5.0    // 18 km/h; faster is not suggested at all

    fun suggest(points: List<PositionPoint>): ActivityType? {
        val speeds = TrackSpeeds.segments(points).map { it.speedMps }
        if (speeds.size < MIN_POINTS) return null
        val median = speeds.sorted()[speeds.size / 2]
        return when {
            median < 0.3 -> null
            median <= WALK_MAX_MPS -> ActivityType.WALKING
            median <= RUN_MAX_MPS -> ActivityType.RUNNING
            else -> null
        }
    }
}

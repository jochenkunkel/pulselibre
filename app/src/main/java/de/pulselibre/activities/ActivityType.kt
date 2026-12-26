package de.pulselibre.activities

import android.content.Context
import de.pulselibre.R
import de.pulselibre.positiontracking.PositionPoint

/**
 * The track-based suggestion classes (#792) and – for migration – the former picker values. Since #812 the user picks
 * from the full FIT sport catalog ([SportCatalog]); [sportId] maps these classes onto it (UNKNOWN has none).
 */
enum class ActivityType(val label: Int, val sportId: Int?) {
    UNKNOWN(R.string.act_type_unknown, null), WALKING(R.string.act_type_walking, 11), RUNNING(R.string.act_type_running, 1),
    CYCLING(R.string.act_type_cycling, 2), HIKING(R.string.act_type_hiking, 17), SWIMMING(R.string.act_type_swimming, 5),
    OTHER(R.string.act_type_other, SportCatalog.GENERIC)
}

/**
 * FIT profile `sport` code the band writes into its session (#792, #812): the code itself is the sport (raw codes outside
 * the catalog are kept). 0 generic, 10 training (the CIRQA stores its walks as 10/130), 254/255: no specific sport.
 */
object FitSportType {
    fun of(sport: Int?): Int? = when (sport) {
        null, SportCatalog.GENERIC, 10, SportCatalog.ALL, SportCatalog.INVALID -> null
        else -> sport
    }
}

/**
 * The user's own classification; it wins over any suggestion and survives restarts and re-imports. Stored as
 * "sport:<FIT id>" (#812); values of the former 7-entry picker ("WALKING" …) are read as their sport (lossless migration).
 */
object ActivityTypeStore {
    private const val PREFS = "activity_types"
    fun get(c: Context, key: String): Int? = parse(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null))
    /** Reads the source-qualified key first and falls back to the pre-G8.3 start-time key. */
    fun get(c: Context, key: String, legacyKey: String?): Int? = get(c, listOfNotNull(key, legacyKey))

    /** Reads the first matching alias: canonical v2, pre-v2 raw key, legacy start-time key. */
    fun get(c: Context, keys: List<String>): Int? = keys.firstNotNullOfOrNull { get(c, it) }
    internal fun parse(v: String?): Int? = when {
        v == null -> null
        v.startsWith("sport:") -> v.removePrefix("sport:").toIntOrNull()
        else -> ActivityType.entries.firstOrNull { it.name == v }?.sportId
    }
    fun set(c: Context, key: String, sportId: Int) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, "sport:$sportId").apply()
    }
    /** All stored choices, for "frequently used" (#812). */
    fun all(c: Context): Map<String, Int> =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.mapNotNull { (k, v) -> parse(v as? String)?.let { k to it } }.toMap()
    fun remove(c: Context, vararg keys: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply { keys.forEach { remove(it) } }.apply()
    }
}

/** #792: activities the user deleted from the list. Band health values stay stored; only the entry is hidden. */
object ActivityHiddenStore {
    const val PREFS = "activity_hidden"
    fun isHidden(c: Context, key: String) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(key, false)
    /** Source-qualified, pre-v2 or historical start-time key: hidden sessions keep their row but skip profile reads. */
    fun isHidden(c: Context, session: BandSession) = isHidden(c, session.preferenceKeys)

    fun isHidden(c: Context, keys: List<String>) = keys.any { isHidden(c, it) }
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
    fun isSaved(c: Context, keys: List<String>) = keys.any { isSaved(c, it) }
    fun save(c: Context, key: String, snapshotJson: String) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, snapshotJson).apply() }
    fun unsave(c: Context, key: String) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(key).apply() }
    fun unsave(c: Context, keys: List<String>) {
        val edit = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        keys.forEach { edit.remove(it) }
        edit.apply()
    }
    fun all(c: Context): Map<String, String> = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
}

package de.pulselibre.activities

import org.json.JSONObject

/**
 * Versioned, non-destructive user correction of one activity's display window (#1419).
 *
 * The original FIT files, raw observations, archived session rows and original GPS points are never modified. A
 * correction is stored separately under the activity's stable key and only describes the user-chosen effective
 * start/end plus an optional snapshot of metrics that could be derived from existing data.
 */
data class ActivityEditSummary(
    val distanceMeters: Double? = null,
    val movingSeconds: Double? = null,
    val pauseSeconds: Double? = null,
    val avgSpeedMps: Double? = null,
    val maxSpeedMps: Double? = null,
    val avgHeartRate: Double? = null,
    val minHeartRate: Double? = null,
    val maxHeartRate: Double? = null,
    val ascentMeters: Double? = null,
    val descentMeters: Double? = null,
    val minAltitudeMeters: Double? = null,
    val maxAltitudeMeters: Double? = null,
    val steps: Double? = null,
    val avgSpo2: Double? = null,
    val avgRespiration: Double? = null,
) {
    internal fun toJson(): JSONObject = JSONObject().apply {
        putNullable("distanceMeters", distanceMeters)
        putNullable("movingSeconds", movingSeconds)
        putNullable("pauseSeconds", pauseSeconds)
        putNullable("avgSpeedMps", avgSpeedMps)
        putNullable("maxSpeedMps", maxSpeedMps)
        putNullable("avgHeartRate", avgHeartRate)
        putNullable("minHeartRate", minHeartRate)
        putNullable("maxHeartRate", maxHeartRate)
        putNullable("ascentMeters", ascentMeters)
        putNullable("descentMeters", descentMeters)
        putNullable("minAltitudeMeters", minAltitudeMeters)
        putNullable("maxAltitudeMeters", maxAltitudeMeters)
        putNullable("steps", steps)
        putNullable("avgSpo2", avgSpo2)
        putNullable("avgRespiration", avgRespiration)
    }

    private fun JSONObject.putNullable(key: String, value: Double?) {
        if (value == null || !value.isFinite()) put(key, JSONObject.NULL) else put(key, value)
    }

    companion object {
        internal fun fromJson(o: JSONObject?): ActivityEditSummary? {
            if (o == null) return null
            fun d(key: String): Double? = if (!o.has(key) || o.isNull(key)) null else o.getDouble(key).takeIf { it.isFinite() }
            return ActivityEditSummary(
                distanceMeters = d("distanceMeters"),
                movingSeconds = d("movingSeconds"),
                pauseSeconds = d("pauseSeconds"),
                avgSpeedMps = d("avgSpeedMps"),
                maxSpeedMps = d("maxSpeedMps"),
                avgHeartRate = d("avgHeartRate"),
                minHeartRate = d("minHeartRate"),
                maxHeartRate = d("maxHeartRate"),
                ascentMeters = d("ascentMeters"),
                descentMeters = d("descentMeters"),
                minAltitudeMeters = d("minAltitudeMeters"),
                maxAltitudeMeters = d("maxAltitudeMeters"),
                steps = d("steps"),
                avgSpo2 = d("avgSpo2"),
                avgRespiration = d("avgRespiration"),
            )
        }
    }
}

data class ActivityEditWindow(
    val activityKey: String,
    val originalStartMs: Long,
    val originalEndMs: Long,
    val startMs: Long,
    val endMs: Long,
    val updatedAtMs: Long,
    val revision: Int = 1,
    val summary: ActivityEditSummary? = null,
) {
    init {
        require(activityKey.isNotBlank()) { "Aktivitätsschlüssel fehlt" }
        require(originalStartMs >= 0L) { "Ungültiger Originalstart" }
        require(originalEndMs > originalStartMs) { "Ungültiges Originalende" }
        require(startMs >= 0L) { "Ungültiger bearbeiteter Start" }
        require(endMs > startMs) { "Das Ende muss nach dem Start liegen" }
        require(updatedAtMs >= 0L) { "Ungültiger Bearbeitungszeitpunkt" }
        require(revision >= 1) { "Ungültige Revision" }
    }

    val edited: Boolean get() = startMs != originalStartMs || endMs != originalEndMs
    val durationMs: Long get() = endMs - startMs
    val originalDurationMs: Long get() = originalEndMs - originalStartMs

    fun toJson(): String = JSONObject().apply {
        put("schema", SCHEMA_VERSION)
        put("activityKey", activityKey)
        put("originalStartMs", originalStartMs)
        put("originalEndMs", originalEndMs)
        put("startMs", startMs)
        put("endMs", endMs)
        put("updatedAtMs", updatedAtMs)
        put("revision", revision)
        if (summary != null) put("summary", summary.toJson())
    }.toString()

    companion object {
        const val SCHEMA_VERSION = 1

        /** Strict parser for the versioned record; corrupt or unsupported records are ignored, never guessed. */
        fun fromJson(raw: String?): ActivityEditWindow? {
            if (raw.isNullOrBlank()) return null
            return try {
                val o = JSONObject(raw)
                if (o.optInt("schema", -1) != SCHEMA_VERSION) return null
                val key = o.getString("activityKey")
                if (!ActivityKeys.isPortable(key)) return null
                val window = ActivityEditWindow(
                    activityKey = key,
                    originalStartMs = o.getLong("originalStartMs"),
                    originalEndMs = o.getLong("originalEndMs"),
                    startMs = o.getLong("startMs"),
                    endMs = o.getLong("endMs"),
                    updatedAtMs = o.getLong("updatedAtMs"),
                    revision = o.getInt("revision"),
                    summary = ActivityEditSummary.fromJson(o.optJSONObject("summary")),
                )
                window
            } catch (_: Exception) {
                null
            }
        }
    }
}

/** SharedPreferences-backed, atomic per-activity correction store; no ActivityDatabase schema change (#1419). */
object ActivityEditStore {
    const val PREFS = ActivityKeys.STORE_ACTIVITY_EDITS

    fun get(context: android.content.Context, key: String): ActivityEditWindow? =
        ActivityEditWindow.fromJson(prefs(context).getString(key, null))?.takeIf { it.activityKey == key }

    fun all(context: android.content.Context): Map<String, ActivityEditWindow> =
        prefs(context).all.mapNotNull { (key, value) ->
            val window = ActivityEditWindow.fromJson(value as? String) ?: return@mapNotNull null
            if (window.activityKey == key) key to window else null
        }.toMap()

    /** Saves one correction atomically (commit on the calling background thread). */
    fun save(context: android.content.Context, window: ActivityEditWindow): Boolean {
        if (!ActivityKeys.isPortable(window.activityKey)) return false
        return prefs(context).edit().putString(window.activityKey, window.toJson()).commit()
    }

    /** Removes the correction so the original activity is shown again; the original data were never changed. */
    fun restoreOriginal(context: android.content.Context, key: String): Boolean =
        prefs(context).edit().remove(key).commit()

    private fun prefs(context: android.content.Context) =
        context.applicationContext.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
}

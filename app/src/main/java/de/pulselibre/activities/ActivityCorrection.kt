package de.pulselibre.activities

import org.json.JSONObject

/** Classification for a stored correction record that cannot be used; never contains stored values. */
enum class ActivityEditInvalidReason(val code: String) {
    WRONG_TYPE("wrong_type"),
    MALFORMED_JSON("malformed_json"),
    UNSUPPORTED_SCHEMA("unsupported_schema"),
    INVALID_KEY("invalid_key"),
    INVALID_FIELDS("invalid_fields"),
    KEY_MISMATCH("key_mismatch"),
}

internal sealed class ActivityEditParseResult {
    data class Valid(val window: ActivityEditWindow) : ActivityEditParseResult()
    data class Invalid(val reason: ActivityEditInvalidReason) : ActivityEditParseResult()
}

data class ActivityEditInvalidEntry(
    val key: String,
    val reason: ActivityEditInvalidReason,
    val actualType: String? = null,
) {
    /** Technical identifier only; never includes the stored value. */
    fun describe(): String =
        if (actualType != null) "$key (${reason.code}, actual=$actualType)" else "$key (${reason.code})"
}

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

        internal fun parseDetailed(raw: String?): ActivityEditParseResult {
            if (raw.isNullOrBlank()) return ActivityEditParseResult.Invalid(ActivityEditInvalidReason.MALFORMED_JSON)
            val o = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return ActivityEditParseResult.Invalid(ActivityEditInvalidReason.MALFORMED_JSON)
            }
            if (o.optInt("schema", -1) != SCHEMA_VERSION) {
                return ActivityEditParseResult.Invalid(ActivityEditInvalidReason.UNSUPPORTED_SCHEMA)
            }
            val key = try { o.getString("activityKey") } catch (_: Exception) {
                return ActivityEditParseResult.Invalid(ActivityEditInvalidReason.INVALID_KEY)
            }
            if (!ActivityKeys.isPortable(key)) return ActivityEditParseResult.Invalid(ActivityEditInvalidReason.INVALID_KEY)
            return try {
                ActivityEditParseResult.Valid(ActivityEditWindow(
                    activityKey = key,
                    originalStartMs = o.getLong("originalStartMs"),
                    originalEndMs = o.getLong("originalEndMs"),
                    startMs = o.getLong("startMs"),
                    endMs = o.getLong("endMs"),
                    updatedAtMs = o.getLong("updatedAtMs"),
                    revision = o.getInt("revision"),
                    summary = ActivityEditSummary.fromJson(o.optJSONObject("summary")),
                ))
            } catch (_: Exception) {
                ActivityEditParseResult.Invalid(ActivityEditInvalidReason.INVALID_FIELDS)
            }
        }

        /** Strict parser for the versioned record; corrupt or unsupported records are ignored, never guessed. */
        fun fromJson(raw: String?): ActivityEditWindow? =
            (parseDetailed(raw) as? ActivityEditParseResult.Valid)?.window
    }
}

/**
 * SharedPreferences-backed, atomic per-activity correction store; no ActivityDatabase schema change (#1419).
 *
 * Persistence contract (#1419 B7): [PREFS] is the single source for user corrections. It is portable through
 * [de.pulselibre.AppSettingsBackup] and therefore through full manual/automatic [de.pulselibre.DatabaseBackup]
 * exports and restores. `ActivityBackup` / a standalone activity-database export intentionally does NOT contain user
 * corrections; preserving edits requires the full backup (app settings + activity database). Corrupt records are
 * never silently deleted: reads ignore them deterministically, [invalidEntries] identifies them by key/reason, and
 * [quarantineInvalid] is the only explicit repair path (copies raw records to local quarantine first).
 */
object ActivityEditStore {
    const val PREFS = ActivityKeys.STORE_ACTIVITY_EDITS
    /** Local-only quarantine copy of explicitly quarantined corrupt records; not part of backups. */
    const val QUARANTINE_PREFS = "activity_edits_quarantine"

    data class QuarantineReport(
        val quarantined: List<ActivityEditInvalidEntry>,
        val failed: Boolean = false,
    )

    internal fun inspectRaw(key: String, raw: Any?): ActivityEditInvalidEntry? = when {
        raw == null -> null
        raw !is String -> ActivityEditInvalidEntry(key, ActivityEditInvalidReason.WRONG_TYPE, raw.javaClass.simpleName)
        else -> when (val parsed = ActivityEditWindow.parseDetailed(raw)) {
            is ActivityEditParseResult.Valid ->
                if (parsed.window.activityKey == key) null
                else ActivityEditInvalidEntry(key, ActivityEditInvalidReason.KEY_MISMATCH)
            is ActivityEditParseResult.Invalid ->
                ActivityEditInvalidEntry(key, parsed.reason)
        }
    }

    fun get(context: android.content.Context, key: String): ActivityEditWindow? {
        val raw = prefs(context).all[key] ?: return null
        if (raw !is String) return null
        val parsed = ActivityEditWindow.parseDetailed(raw) as? ActivityEditParseResult.Valid ?: return null
        return parsed.window.takeIf { it.activityKey == key }
    }

    fun all(context: android.content.Context): Map<String, ActivityEditWindow> =
        prefs(context).all.mapNotNull { (key, value) ->
            if (value !is String) return@mapNotNull null
            val parsed = ActivityEditWindow.parseDetailed(value) as? ActivityEditParseResult.Valid ?: return@mapNotNull null
            if (parsed.window.activityKey == key) key to parsed.window else null
        }.toMap()

    /** Deterministically lists every stored record that cannot be used; does not modify or delete anything. */
    fun invalidEntries(context: android.content.Context): List<ActivityEditInvalidEntry> =
        prefs(context).all.mapNotNull { (key, value) -> inspectRaw(key, value) }
            .sortedBy { it.key }

    /**
     * Explicit repair: copies invalid raw records to [QUARANTINE_PREFS], then removes only those invalid keys from
     * the active store. Valid corrections and all other data remain untouched. Idempotent; repeated calls return an
     * empty list once nothing invalid remains. If any commit fails, nothing is deleted from the active store.
     */
    fun quarantineInvalid(context: android.content.Context): QuarantineReport {
        val invalid = invalidEntries(context)
        if (invalid.isEmpty()) return QuarantineReport(emptyList())
        val active = prefs(context)
        val snapshot = active.all
        val quarantine = quarantinePrefs(context).edit()
        val now = System.currentTimeMillis()
        invalid.forEach { entry ->
            val encoded = encodeQuarantineValue(snapshot[entry.key])
            quarantine.putString(entry.key, encoded)
            quarantine.putString("${entry.key}#reason", entry.reason.code)
            quarantine.putString("${entry.key}#actualType", entry.actualType.orEmpty())
            quarantine.putLong("${entry.key}#quarantinedAtMs", now)
        }
        if (!quarantine.commit()) return QuarantineReport(emptyList(), failed = true)
        val remove = active.edit()
        invalid.forEach { remove.remove(it.key) }
        if (!remove.commit()) return QuarantineReport(emptyList(), failed = true)
        return QuarantineReport(invalid)
    }

    internal fun encodeQuarantineValue(value: Any?): String = when (value) {
        is String -> "string:$value"
        is Int -> "int:$value"
        is Long -> "long:$value"
        is Float -> "float:$value"
        is Boolean -> "boolean:$value"
        is Set<*> -> "string_set:" + value.joinToString(",")
        else -> "unknown:" + (value?.javaClass?.simpleName ?: "null")
    }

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

    private fun quarantinePrefs(context: android.content.Context) =
        context.applicationContext.getSharedPreferences(QUARANTINE_PREFS, android.content.Context.MODE_PRIVATE)
}

/** Stable technical summary for warnings/dialogs; never includes preference values. */
fun List<ActivityEditInvalidEntry>.describeInvalidEdits(max: Int = 3): String =
    take(max).joinToString("; ") { it.describe() } + if (size > max) "; …" else ""

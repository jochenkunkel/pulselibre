package de.pulselibre

import android.content.Context
import de.pulselibre.activities.ActivityEditInvalidEntry
import de.pulselibre.activities.ActivityEditInvalidReason
import de.pulselibre.activities.ActivityEditStore
import de.pulselibre.activities.ActivityKeys
import org.json.JSONObject

/**
 * Portable user configuration and saved activity presentation state. Each known store/key is allowlisted below; runtime,
 * diagnostic, credential-like and device/session state is excluded so restore cannot revive stale protocol state.
 *
 * One JSON line per value: `{"store":…, "key":…, "type":"string|int|long|float|boolean", "value":…}`.
 */
internal object AppSettingsBackup {
    const val ENTRY = "app_settings.jsonl"
    val LEGACY_STORES = listOf("local_personal_profile", "app_appearance", "activity_detection", "recording_settings", "dashboard_display",
        "activity_types", "activity_hidden", "activity_saved", "history_charts", "activity_places_v2", "activity_edits")
    val NEW_STORES = listOf("activity_groups", "analysis_groups", "device_groups", "activity_multi_profile", "position_tracking", "sport_recognition", "daily_backup", "gamification", "step_goals")
    val STORES = LEGACY_STORES + NEW_STORES
    /** Persistent stores explicitly classified as runtime, diagnostics, test-lab, cache, or device/session state. */
    val NON_PORTABLE_STORES = setOf(
        "aggregation_maintenance_diagnostics", "band_activity", "fit_inventory_scan", "bluetooth_permission", "cirqa_5030_only",
        "cirqa_directory_after_chain", "cirqa_directory_read_v2", "cirqa_file_access", "cirqa_file_flags",
        "cirqa_historical_sync_v1", "cirqa_item_list_repeatability", "cirqa_next_transaction_probe", "explicit_app_exit",
        "cirqa_recorder_state", "cirqa_sync_attempt", "cirqa_targeted_pull_manifest_v1", "cirqa_test_laboratory",
        "communication_trace", "dashboard_diagnostics", "historical_sync_energy_policy", "live_first_history_scheduler",
        "storage_maintenance", "measurement_device_selection", "generic_provenance_migration_diagnostics",
        "wearable_canonical_diagnostics", "activity_edits_quarantine"
    )
    private val PROFILE_KEYS = setOf(
        // Current and legacy profile fields.
        "display_name", "gender", "birth_date", "age_years", "birth_year", "height_cm", "weight_kg", "step_goal",
        "wrist", "units", "sleep_goal_hours", "resting_hr", "profile_note",
        // Durable user choices colocated in the profile store.
        "spo2_display_green_from", "spo2_display_red_below", "fit_parser_fields_store", "fit_originals_keep",
        "rollup_raw_days", "rollup_hour_days", "rollup_3h_days", "sleep_diagram_retention_days",
        "aggregation_859_raw_days", "aggregation_859_initialized", "diagnostic_event_days", "place_names_enabled",
        "energy_level_enabled", "energy_goal_enabled", "energy_target_deficit_kcal", "energy_activity_level",
        "energy_auto_calibration", "energy_intake_kcal", "energy_formula_parameter",
        "history_refresh_new_data_min", "history_refresh_idle_min"
    )
    private val EXACT_KEYS = mapOf(
        "local_personal_profile" to PROFILE_KEYS,
        "app_appearance" to setOf("theme", "language"),
        "activity_detection" to setOf("rest_below", "sport_above", "window_minutes", "detect_when_app_not_visible"),
        "recording_settings" to setOf("auto_start_on_app_launch"),
        "dashboard_display" to setOf("layout_v1", "tile_config_v1"),
        "position_tracking" to setOf("enabled"),
        "sport_recognition" to setOf("learning_enabled"),
        // SAF grants and managed document IDs are device-local and never portable.
        "daily_backup" to setOf("enabled", "tree_uri", "hour", "minute", "mode", "keep_count"),
        "step_goals" to setOf("history_v1", "dynamic_cap")
    )
    private val EXACT_TYPES = mapOf(
        "local_personal_profile" to buildMap {
            (setOf("display_name", "gender", "birth_date", "age_years", "birth_year", "height_cm", "weight_kg", "step_goal",
                "wrist", "units", "sleep_goal_hours", "resting_hr", "profile_note") + setOf("fit_parser_fields_store", "fit_originals_keep",
                "place_names_enabled")).forEach { put(it, if (it in setOf("fit_parser_fields_store", "fit_originals_keep", "place_names_enabled")) "boolean" else "string") }
            (setOf("spo2_display_green_from", "spo2_display_red_below", "rollup_raw_days", "rollup_hour_days", "rollup_3h_days",
                "sleep_diagram_retention_days", "aggregation_859_raw_days", "diagnostic_event_days", "energy_target_deficit_kcal",
                "history_refresh_new_data_min", "history_refresh_idle_min")).forEach { put(it, "int") }
            put("aggregation_859_initialized", "boolean")
            setOf("energy_level_enabled", "energy_goal_enabled", "energy_auto_calibration").forEach { put(it, "boolean") }
            setOf("energy_activity_level", "energy_intake_kcal", "energy_formula_parameter").forEach { put(it, "string") }
        },
        "app_appearance" to mapOf("theme" to "string", "language" to "string"),
        "activity_detection" to mapOf("rest_below" to "int", "sport_above" to "int", "window_minutes" to "int",
            "detect_when_app_not_visible" to "boolean"),
        "recording_settings" to mapOf("auto_start_on_app_launch" to "boolean"),
        "dashboard_display" to mapOf("layout_v1" to "string", "tile_config_v1" to "string"),
        "history_charts" to mapOf("history_layout_v1" to "string"),
        "position_tracking" to mapOf("enabled" to "boolean"),
        "sport_recognition" to mapOf("learning_enabled" to "boolean"),
        "daily_backup" to mapOf("enabled" to "boolean", "tree_uri" to "string", "hour" to "int",
            "minute" to "int", "mode" to "string", "keep_count" to "int"),
        "step_goals" to mapOf("history_v1" to "string", "dynamic_cap" to "int")
    )
    private val STORE_NAME = Regex("[a-z0-9_]{1,64}")
    private val KEY = Regex("[A-Za-z0-9_.:-]{1,64}")
    private val DYNAMIC_KEY_RULES: Map<String, Regex> = mapOf(
        "local_personal_profile" to Regex("aggregation_859_(5m|15m|1h|3h|day)_(enabled|days)"),
        "history_charts" to Regex("(history_layout_v1|expanded_[a-z0-9_]{1,48})"),
        // These stores contain only persisted fold/open state for user-facing groups.
        "activity_groups" to KEY,
        "analysis_groups" to KEY,
        "device_groups" to KEY,
        // Chunk prefix is versioned; keep legacy state_v1 chunks read-compatible for old backups/migration.
        "gamification" to Regex("state_v(1|2|3)_[0-9]{3}")
    )
    private val EXCLUDED_KEYS = mapOf(
        "local_personal_profile" to setOf("spo2_device_validation_recorded"),
        "dashboard_display" to setOf("pulse_context"), // removed legacy derived state
        "recording_settings" to setOf("boot_restore_last"), // device-local boot diagnostic (#1049)
        "position_tracking" to setOf("active_session", "bg_location_asked"),
        "daily_backup" to setOf("managed_uris", "managed_tree_uri", "pending_uri", "last_success_ms", "last_error_code", "next_run_ms",
            "last_error_detail", "last_error_at_ms") // #1147 status, device-local
    )
    /**
     * Keys an older app version wrote that no current code reads (e.g. `fit_raw_fields_keep`, replaced by
     * `fit_parser_fields_store` in #812). Export skips them so a stale value cannot block a backup; restore accepts
     * them from older backups with the recorded type and drops them. Values are never written back.
     */
    private val RETIRED_KEYS = mapOf(
        "local_personal_profile" to mapOf("fit_raw_fields_keep" to "boolean")
    )
    private const val MAX_STRING = 16 * 1024
    // Activity type/place histories grow with use. Keep a generous finite bound and a byte bound on both paths.
    internal const val MAX_VALUES = 100_000
    internal const val MAX_TOTAL_BYTES = 64L * 1024L * 1024L

    data class Value(val store: String, val key: String, val value: Any)

    enum class ExportFailure { UNSUPPORTED_VALUE, INVALID_VALUE, LIMIT_EXCEEDED }
    class ExportException(
        val failure: ExportFailure,
        val store: String? = null,
        val key: String? = null,
        val actualType: String? = null,
        val requiredType: String? = null
    ) : IllegalStateException() {
        // Technical identifiers only. Never include preference values in diagnostics.
        fun diagnostic(): String = listOfNotNull(
            store?.let { "store=$it" },
            key?.let { "key=$it" },
            actualType?.let { "actual=$it" },
            requiredType?.let { "expected=$it" }
        ).joinToString(", ")
    }

    fun export(context: Context, emit: (String) -> Unit) {
        // Take one coherent snapshot across Gamification and its canonical step-goal settings. Serialization and
        // downstream file/network adapters (the emit callback) run after releasing the shared state lock.
        val snapshot = de.pulselibre.gamification.GamificationStore.withGlobalLock {
            // Rewrite pre-v2 raw activity keys first so existing settings stay backed up without loosening validation.
            ActivityKeys.migrateLegacyPreferences(context)
            STORES.associateWith { store ->
                context.getSharedPreferences(store, Context.MODE_PRIVATE).all.toSortedMap()
            }
        }
        var records = 0
        var bytes = 0L
        for (store in STORES) {
            snapshot.getValue(store).forEach { (key, value) ->
                if (EXCLUDED_KEYS[store]?.contains(key) == true) return@forEach
                if (RETIRED_KEYS[store]?.containsKey(key) == true) return@forEach
                if (!isPortableKey(store, key)) throw ExportException(ExportFailure.INVALID_VALUE, store, key)
                val type = when (value) {
                    is String -> "string"; is Int -> "int"; is Long -> "long"; is Float -> "float"; is Boolean -> "boolean"
                    is Set<*> -> "string_set"
                    else -> throw ExportException(ExportFailure.UNSUPPORTED_VALUE, store, key, value?.javaClass?.simpleName)
                }
                if (type != expectedType(store, key)) throw ExportException(ExportFailure.INVALID_VALUE, store, key, type, expectedType(store, key))
                if (store == "daily_backup") {
                    try {
                        validateDailyBackupValue(key, value)
                    } catch (_: IllegalArgumentException) {
                        throw ExportException(ExportFailure.INVALID_VALUE, store, key, type, expectedType(store, key))
                    }
                }
                if (!KEY.matches(key) || (value is String && value.length > MAX_STRING) ||
                    (value is Set<*> && (value.size > MAX_VALUES || value.any { it !is String || it.length > MAX_STRING }))) {
                    throw ExportException(ExportFailure.INVALID_VALUE, store, key, type, expectedType(store, key))
                }
                val line = JSONObject().put("store", store).put("key", key).put("type", type)
                    .put("value", when (value) {
                        is Float -> value.toDouble()
                        is Set<*> -> org.json.JSONArray(value.filterIsInstance<String>().sorted())
                        else -> value
                    }).toString()
                records++
                bytes += line.toByteArray(Charsets.UTF_8).size + 1L
                if (records > MAX_VALUES || bytes > MAX_TOTAL_BYTES) throw ExportException(ExportFailure.LIMIT_EXCEEDED)
                emit(line)
            }
        }
    }

    /** Strict parser: unknown stores, keys, types or oversized values reject the whole backup before restore. */
    fun parse(line: String): Value {
        val o = JSONObject(line)
        require(o.length() == 4) { "Ungültiger Einstellungseintrag im Backup" }
        val store = o.getString("store")
        // 29.11.2026 (S10 -> S25): a store renamed or dropped in a newer/older app version must not make the whole backup
        // unusable; the name is still format-checked, and restore() writes only the stores this version knows.
        require(STORE_NAME.matches(store)) { "Ungültiger Einstellungsbereich im Backup" }
        val key = o.getString("key")
        require(KEY.matches(key)) { "Ungültiger Einstellungsname im Backup" }
        require(isPortableKey(store, key)) { "Nicht portabler Einstellungswert im Backup" }
        val value: Any = when (o.getString("type")) {
            "string" -> o.get("value").let { require(it is String && it.length <= MAX_STRING) { "Ungültiger Einstellungswert" }; it }
            "int" -> o.get("value").let { require(it is Int) { "Ungültiger Einstellungswert" }; it }
            "long" -> o.get("value").let { require(it is Int || it is Long) { "Ungültiger Einstellungswert" }; (it as Number).toLong() }
            "float" -> o.get("value").let {
                require(it is Number && it.toDouble().isFinite()) { "Ungültiger Einstellungswert" }
                it.toDouble().toFloat().also { value -> require(value.isFinite()) { "Ungültiger Einstellungswert" } }
            }
            "boolean" -> o.get("value").let { require(it is Boolean) { "Ungültiger Einstellungswert" }; it }
            "string_set" -> o.get("value").let { raw ->
                require(raw is org.json.JSONArray && raw.length() <= MAX_VALUES) { "Ungültiger Einstellungswert" }
                buildSet {
                    for (i in 0 until raw.length()) {
                        val item = raw.get(i)
                        require(item is String && item.length <= MAX_STRING && add(item)) { "Ungültiger Einstellungswert" }
                    }
                }
            }
            else -> throw IllegalArgumentException("Unbekannter Einstellungstyp im Backup")
        }
        if (store in STORES) require(expectedType(store, key) == typeName(value)) { "Einstellungstyp passt nicht zum Einstellungsnamen" }
        return Value(store, key, value).also(::validateValue)
    }

    /** Returns the identity of a well-formed retired entry (to be dropped), or null for every other line. */
    private fun retiredIdentity(line: String): Pair<String, String>? {
        val o = JSONObject(line)
        if (o.length() != 4) return null
        val store = o.optString("store")
        val key = o.optString("key")
        val type = RETIRED_KEYS[store]?.get(key) ?: return null
        require(o.optString("type") == type) { "Einstellungstyp passt nicht zum Einstellungsnamen" }
        require(type != "boolean" || o.opt("value") is Boolean) { "Ungültiger Einstellungswert" }
        return store to key
    }

    /** Per-line archive check: well-formed retired entries are accepted (and later dropped); all others are parsed strictly. */
    fun validateLine(line: String) {
        if (retiredIdentity(line) == null) parse(line)
    }

    fun validateAll(lines: Sequence<String>): List<Value> {
        var bytes = 0L
        val values = ArrayList<Value>()
        val identities = HashSet<Pair<String, String>>()
        lines.forEach { line ->
            bytes += line.toByteArray(Charsets.UTF_8).size + 1L
            require(bytes <= MAX_TOTAL_BYTES) { "Einstellungssicherung überschreitet das Größenlimit" }
            require(values.size < MAX_VALUES) { "Zu viele Einstellungen im Backup" }
            retiredIdentity(line)?.let { retired ->
                require(identities.add(retired)) { "Doppelte Einstellung im Backup" }
                return@forEach
            }
            val value = parse(line)
            require(identities.add(value.store to value.key)) { "Doppelte Einstellung im Backup" }
            values += value
        }
        return values
    }

    /**
     * Deterministically classifies activity corrections contained in validated settings values without modifying or
     * rejecting them. Malformed JSON stays representable for backup/restore compatibility and is surfaced here (and
     * in the UI) instead of being treated as a usable correction.
     */
    fun activityEditProblems(values: List<Value>): List<ActivityEditInvalidEntry> =
        values.filter { it.store == ActivityKeys.STORE_ACTIVITY_EDITS }.mapNotNull { value ->
            val raw = value.value
            if (raw !is String) {
                ActivityEditInvalidEntry(value.key, ActivityEditInvalidReason.WRONG_TYPE, raw.javaClass.simpleName)
            } else {
                ActivityEditStore.inspectRaw(value.key, raw)
            }
        }.sortedBy { it.key }

    /**
     * Replaces the selected stores with the backup's values (stores missing in the backup are emptied, i.e. defaults).
     * The caller applies theme and language on the main thread afterwards (AppAppearance.apply, activity recreate).
     */
    fun restore(context: Context, values: List<Value>, stores: List<String> = STORES) {
        values.forEach(::validateValue)
        require(stores.all { it in STORES })
        de.pulselibre.gamification.GamificationStore.withGlobalLock {
            for (store in stores) {
                val preferences = context.getSharedPreferences(store, Context.MODE_PRIVATE)
                val localValues = preferences.all.filterKeys { EXCLUDED_KEYS[store]?.contains(it) == true }
                val edit = preferences.edit().clear()
                localValues.forEach { (key, value) ->
                    when (value) {
                        is String -> edit.putString(key, value)
                        is Int -> edit.putInt(key, value)
                        is Long -> edit.putLong(key, value)
                        is Float -> edit.putFloat(key, value)
                        is Boolean -> edit.putBoolean(key, value)
                        is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                        else -> throw IllegalStateException("Unsupported local preference value in $store/$key")
                    }
                }
                values.filter { it.store == store }.forEach { v ->
                    when (val x = v.value) {
                        is String -> edit.putString(v.key, x); is Int -> edit.putInt(v.key, x); is Long -> edit.putLong(v.key, x)
                        is Float -> edit.putFloat(v.key, x); is Boolean -> edit.putBoolean(v.key, x)
                        is Set<*> -> edit.putStringSet(v.key, x.filterIsInstance<String>().toSet())
                    }
                }
                check(edit.commit()) { "Einstellungen konnten nicht gespeichert werden ($store)" }
            }
        }
        DashboardTileStatisticsCache.invalidate()
    }

    private fun validateValue(value: Value) {
        require(STORE_NAME.matches(value.store) && KEY.matches(value.key)) { "Ungültiger Einstellungsname im Backup" }
        require(isPortableKey(value.store, value.key)) { "Nicht portabler Einstellungswert im Backup" }
        when (val item = value.value) {
            is String -> require(item.length <= MAX_STRING) { "Ungültiger Einstellungswert" }
            is Set<*> -> require(item.size <= MAX_VALUES && item.all { it is String && it.length <= MAX_STRING }) { "Ungültiger Einstellungswert" }
            is Int, is Long, is Boolean -> Unit
            is Float -> require(item.isFinite()) { "Ungültiger Einstellungswert" }
            else -> throw IllegalArgumentException("Unbekannter Einstellungstyp im Backup")
        }
        require(value.store !in STORES || expectedType(value.store, value.key) == typeName(value.value)) {
            "Einstellungstyp passt nicht zum Einstellungsnamen"
        }
        if (value.store == "daily_backup") validateDailyBackupValue(value.key, value.value)
    }

    private fun validateDailyBackupValue(key: String, value: Any) {
        when (key) {
            "enabled" -> require(value is Boolean)
            "tree_uri" -> require(value is String && value.length <= MAX_STRING &&
                (value.isEmpty() || value.startsWith("content://")))
            "hour" -> require(value is Int && value in 0..23)
            "minute" -> require(value is Int && value in 0..59)
            "mode" -> require(value is String && value in DailyBackupPolicy.Mode.entries.map { it.name })
            "keep_count" -> require(value is Int && value in DailyBackupPolicy.MIN_KEEP_COUNT..DailyBackupPolicy.MAX_KEEP_COUNT)
            else -> throw IllegalArgumentException("Nicht portabler täglicher Backup-Wert")
        }
    }

    private fun isPortableKey(store: String, key: String): Boolean = store !in STORES ||
        EXACT_KEYS[store]?.contains(key) == true ||
        (store in ACTIVITY_KEY_STORES && ActivityKeys.isPortable(key)) ||
        DYNAMIC_KEY_RULES[store]?.matches(key) == true

    private val ACTIVITY_KEY_STORES: Set<String> = setOf(
        ActivityKeys.STORE_ACTIVITY_TYPES, ActivityKeys.STORE_ACTIVITY_HIDDEN, ActivityKeys.STORE_ACTIVITY_SAVED,
        ActivityKeys.STORE_ACTIVITY_PLACES, ActivityKeys.STORE_ACTIVITY_MULTI_PROFILE, ActivityKeys.STORE_ACTIVITY_EDITS
    )

    private fun expectedType(store: String, key: String): String? {
        if (!isPortableKey(store, key)) return null
        EXACT_TYPES[store]?.get(key)?.let { return it }
        if (store == "local_personal_profile") return if (key.endsWith("_enabled")) "boolean" else "int"
        return when (store) {
            "activity_types", "activity_saved", "activity_places_v2", "activity_edits" -> "string"
            "activity_hidden", "activity_groups", "analysis_groups", "device_groups" -> "boolean"
            "history_charts" -> if (key == "history_layout_v1") "string" else "boolean"
            "activity_multi_profile" -> "string_set"
            "gamification" -> "string"
            else -> null
        }
    }

    private fun typeName(value: Any): String = when (value) {
        is String -> "string"; is Int -> "int"; is Long -> "long"; is Float -> "float"; is Boolean -> "boolean"
        is Set<*> -> "string_set"; else -> "unsupported"
    }
}

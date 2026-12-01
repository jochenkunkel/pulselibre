package de.pulselibre

import android.content.Context
import org.json.JSONObject

/**
 * Personal configuration in the backup (owner request 26.11.2026, backup v12): profile (name, birth date, sex, height,
 * weight, goals, wrist, units, resting pulse, note, SpO₂ thresholds), theme and language, activity detection, recording
 * auto-start and the dashboard layout. Only these user stores are written; technical state (BLE attempt gates,
 * recorder flags, diagnostics) never is, so a restore cannot revive a stale protocol state.
 *
 * One JSON line per value: `{"store":…, "key":…, "type":"string|int|long|float|boolean", "value":…}`.
 */
internal object AppSettingsBackup {
    const val ENTRY = "app_settings.jsonl"
    val STORES = listOf("local_personal_profile", "app_appearance", "activity_detection", "recording_settings", "dashboard_display",
        // #792: the user's own activity types (key = "band:<start ms>" or "gps:<start ms>")
        "activity_types", "activity_hidden", "activity_saved",
        // Verlauf: folded charts and the user's section layout; place names already looked up (no second request)
        "history_charts", "activity_places_v2")
    private val STORE_NAME = Regex("[a-z0-9_]{1,64}")
    private val KEY = Regex("[A-Za-z0-9_.:-]{1,64}")
    private const val MAX_STRING = 16 * 1024
    // Activity type/place histories grow with use. Keep a generous finite bound and a byte bound on both paths.
    internal const val MAX_VALUES = 100_000
    internal const val MAX_TOTAL_BYTES = 64L * 1024L * 1024L

    data class Value(val store: String, val key: String, val value: Any)

    enum class ExportFailure { UNSUPPORTED_VALUE, INVALID_VALUE, LIMIT_EXCEEDED }
    class ExportException(val failure: ExportFailure) : IllegalStateException()

    fun export(context: Context, emit: (String) -> Unit) {
        var records = 0
        var bytes = 0L
        for (store in STORES) {
            context.getSharedPreferences(store, Context.MODE_PRIVATE).all.toSortedMap().forEach { (key, value) ->
                val type = when (value) {
                    is String -> "string"; is Int -> "int"; is Long -> "long"; is Float -> "float"; is Boolean -> "boolean"
                    else -> throw ExportException(ExportFailure.UNSUPPORTED_VALUE)
                }
                if (!KEY.matches(key) || (value is String && value.length > MAX_STRING)) {
                    throw ExportException(ExportFailure.INVALID_VALUE)
                }
                val line = JSONObject().put("store", store).put("key", key).put("type", type)
                    .put("value", if (value is Float) value.toDouble() else value).toString()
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
        val value: Any = when (o.getString("type")) {
            "string" -> o.get("value").let { require(it is String && it.length <= MAX_STRING) { "Ungültiger Einstellungswert" }; it }
            "int" -> o.get("value").let { require(it is Int) { "Ungültiger Einstellungswert" }; it }
            "long" -> o.get("value").let { require(it is Int || it is Long) { "Ungültiger Einstellungswert" }; (it as Number).toLong() }
            "float" -> o.get("value").let {
                require(it is Number && it.toDouble().isFinite()) { "Ungültiger Einstellungswert" }
                it.toDouble().toFloat().also { value -> require(value.isFinite()) { "Ungültiger Einstellungswert" } }
            }
            "boolean" -> o.get("value").let { require(it is Boolean) { "Ungültiger Einstellungswert" }; it }
            else -> throw IllegalArgumentException("Unbekannter Einstellungstyp im Backup")
        }
        return Value(store, key, value)
    }

    fun validateAll(lines: Sequence<String>): List<Value> {
        var bytes = 0L
        val values = ArrayList<Value>()
        val identities = HashSet<Pair<String, String>>()
        lines.forEach { line ->
            bytes += line.toByteArray(Charsets.UTF_8).size + 1L
            require(bytes <= MAX_TOTAL_BYTES) { "Einstellungssicherung überschreitet das Größenlimit" }
            require(values.size < MAX_VALUES) { "Zu viele Einstellungen im Backup" }
            val value = parse(line)
            require(identities.add(value.store to value.key)) { "Doppelte Einstellung im Backup" }
            values += value
        }
        return values
    }

    /**
     * Replaces the five stores with the backup's values (stores missing in the backup are emptied, i.e. defaults).
     * The caller applies theme and language on the main thread afterwards (AppAppearance.apply, activity recreate).
     */
    fun restore(context: Context, values: List<Value>) {
        values.forEach(::validateValue)
        for (store in STORES) {
            val edit = context.getSharedPreferences(store, Context.MODE_PRIVATE).edit().clear()
            values.filter { it.store == store }.forEach { v ->
                when (val x = v.value) {
                    is String -> edit.putString(v.key, x); is Int -> edit.putInt(v.key, x); is Long -> edit.putLong(v.key, x)
                    is Float -> edit.putFloat(v.key, x); is Boolean -> edit.putBoolean(v.key, x)
                }
            }
            check(edit.commit()) { "Einstellungen konnten nicht gespeichert werden ($store)" }
        }
    }

    private fun validateValue(value: Value) {
        require(STORE_NAME.matches(value.store) && KEY.matches(value.key)) { "Ungültiger Einstellungsname im Backup" }
        when (val item = value.value) {
            is String -> require(item.length <= MAX_STRING) { "Ungültiger Einstellungswert" }
            is Int, is Long, is Boolean -> Unit
            is Float -> require(item.isFinite()) { "Ungültiger Einstellungswert" }
            else -> throw IllegalArgumentException("Unbekannter Einstellungstyp im Backup")
        }
    }
}

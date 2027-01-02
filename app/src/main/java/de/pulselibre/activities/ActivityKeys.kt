package de.pulselibre.activities

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.util.Base64

/**
 * Versioned, portable contract for activity-bound preference keys.
 *
 * - `band:<startMs>` (v1 legacy): historical start-time key for band sessions without provenance and for
 *   forward-only lookup of pre-G8.3 preferences. Still portable and backed up.
 * - `gps:<startMs>` (v1): phone-only track key, unchanged.
 * - `band:v2:<startMs>:<token>` (v2 compact source identity): token is the unpadded base64url encoding of the first
 *   120 bits (15 bytes) of SHA-256 over a domain-separated, length-prefixed tuple of version, startMs,
 *   sourceDeviceId and sourceRecordId. Two activities starting at the same millisecond on different devices or
 *   from different FIT source records therefore have distinct keys. The key is at most 45 characters and stays
 *   portable in every activity store, including the `activity_groups` fold prefixes (maximum 64 characters).
 *
 * The pre-v2 raw key (`band:<startMs>:<sourceDeviceId>:<sourceRecordId>`) was unbounded in length, exposed the
 * raw SHA-256 and could contain arbitrary device characters. It is accepted only as local migration input and is
 * never a portable backup key. [migrateLegacyPreferences] rewrites it losslessly to the canonical v2 key.
 */
internal object ActivityKeys {
    const val STORE_ACTIVITY_TYPES = "activity_types"
    const val STORE_ACTIVITY_HIDDEN = "activity_hidden"
    const val STORE_ACTIVITY_SAVED = "activity_saved"
    const val STORE_ACTIVITY_PLACES = "activity_places_v2"
    const val STORE_ACTIVITY_MULTI_PROFILE = "activity_multi_profile"
    const val STORE_ACTIVITY_GROUPS = "activity_groups"
    const val STORE_ACTIVITY_EDITS = "activity_edits"

    private val ACTIVITY_STORES = listOf(
        STORE_ACTIVITY_TYPES, STORE_ACTIVITY_HIDDEN, STORE_ACTIVITY_SAVED,
        STORE_ACTIVITY_PLACES, STORE_ACTIVITY_MULTI_PROFILE, STORE_ACTIVITY_EDITS
    )
    private val FOLD_PREFIXES = listOf("entry_", "activity_header_", "activity_pace_", "activity_elevation_")
    private val LEGACY_BAND = Regex("band:[0-9]{1,16}")
    private val TRACK = Regex("gps:[0-9]{1,16}")
    private val SOURCE_V2 = Regex("band:v2:[0-9]{1,16}:[A-Za-z0-9_-]{20}")
    private val RAW_SOURCE = Regex(
        "band:([0-9]{1,16}):(.+):(legacy:-?[0-9]{1,19}|[0-9a-fA-F]{64}:[0-9]{1,10})",
        RegexOption.DOT_MATCHES_ALL
    )

    fun legacyBandKey(startMs: Long): String = "band:$startMs"
    fun trackKey(startMs: Long): String = "gps:$startMs"

    /** Canonical v2 source-qualified key; deterministic across re-imports and restarts. */
    fun sourceKey(startMs: Long, sourceDeviceId: String, sourceRecordId: String): String {
        require(startMs >= 0 && startMs.toString().length <= 16) { "Ungültiger Aktivitätszeitpunkt" }
        val material = buildString {
            append("pulselibre.activity-key.v2\u0000")
            append(startMs); append('\u0000')
            append(sourceDeviceId.length); append(':'); append(sourceDeviceId); append('\u0000')
            append(sourceRecordId.length); append(':'); append(sourceRecordId)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.copyOf(15))
        return "band:v2:$startMs:$token"
    }

    /** Pre-v2 raw key kept only as local lookup/migration alias, never as a portable backup key. */
    fun rawSourceKey(startMs: Long, sourceDeviceId: String, sourceRecordId: String): String =
        "band:$startMs:$sourceDeviceId:$sourceRecordId"

    fun isPortable(key: String): Boolean =
        LEGACY_BAND.matches(key) || TRACK.matches(key) || SOURCE_V2.matches(key)

    fun isRawSourceKey(key: String): Boolean = RAW_SOURCE.matches(key)

    /** Maps a pre-v2 raw source key to its canonical v2 key, or null for every other key. */
    fun migrateRawSourceKey(rawKey: String): String? {
        val match = RAW_SOURCE.matchEntire(rawKey) ?: return null
        val startMs = match.groupValues[1].toLongOrNull() ?: return null
        return sourceKey(startMs, match.groupValues[2], match.groupValues[3])
    }

    fun migrateModelKey(key: String): String = migrateRawSourceKey(key) ?: key

    fun preferenceKeys(session: BandSession): List<String> = buildList {
        add(session.sessionKey)
        val identityStart = session.identityStartMs ?: session.startMs
        if (session.sourceDeviceId.isNotBlank() || session.sourceRecordId.isNotBlank()) {
            add(rawSourceKey(identityStart, session.sourceDeviceId, session.sourceRecordId))
        }
        add(session.legacyKey)
    }.distinct()

    fun preferenceKeys(entry: ActivityEntry): List<String> {
        entry.band?.let { return preferenceKeys(it) }
        val identityStart = entry.originalStartMs ?: entry.startMs
        return listOf(trackKey(identityStart))
    }

    /**
     * Rewrites pre-v2 raw activity keys in all activity-bound preference stores (including fold state) to the
     * canonical v2 key without changing values. Idempotent; returns the number of rewritten entries. If the
     * canonical key already exists its value wins and the obsolete raw alias is removed. A collision between two
     * distinct raw entries with different values aborts instead of merging activities.
     */
    fun migrateLegacyPreferences(context: Context): Int {
        var migrated = 0
        for (store in ACTIVITY_STORES) {
            migrated += migrateStore(storePreferences(context, store)) { key ->
                migrateRawSourceKey(key)
            }
        }
        migrated += migrateStore(context.getSharedPreferences(STORE_ACTIVITY_GROUPS, Context.MODE_PRIVATE)) { key ->
            val prefix = FOLD_PREFIXES.firstOrNull { key.startsWith(it) } ?: return@migrateStore null
            migrateRawSourceKey(key.removePrefix(prefix))?.let { prefix + it }
        }
        return migrated
    }

    private fun storePreferences(context: Context, store: String): SharedPreferences = when (store) {
        STORE_ACTIVITY_TYPES -> context.getSharedPreferences("activity_types", Context.MODE_PRIVATE)
        STORE_ACTIVITY_HIDDEN -> context.getSharedPreferences("activity_hidden", Context.MODE_PRIVATE)
        STORE_ACTIVITY_SAVED -> context.getSharedPreferences("activity_saved", Context.MODE_PRIVATE)
        STORE_ACTIVITY_PLACES -> context.getSharedPreferences("activity_places_v2", Context.MODE_PRIVATE)
        STORE_ACTIVITY_MULTI_PROFILE -> context.getSharedPreferences("activity_multi_profile", Context.MODE_PRIVATE)
        STORE_ACTIVITY_EDITS -> context.getSharedPreferences("activity_edits", Context.MODE_PRIVATE)
        else -> throw IllegalArgumentException("Unbekannter Aktivitätsspeicher")
    }

    private fun migrateStore(preferences: SharedPreferences, targetFor: (String) -> String?): Int {
        val all = preferences.all
        val pending = LinkedHashMap<String, Any>()
        val sources = ArrayList<String>()
        for ((source, value) in all) {
            val target = targetFor(source) ?: continue
            val item: Any = value ?: continue
            if (target == source || !isWritableValue(item)) continue
            if (!all.containsKey(target)) {
                val existing = pending[target]
                if (existing != null && existing != item) {
                    throw IllegalStateException("Aktivitätsschlüssel-Kollision bei der Migration")
                }
                if (existing == null) pending[target] = item
            }
            sources += source
        }
        if (sources.isEmpty()) return 0
        val editor = preferences.edit()
        pending.forEach { (target, value) -> put(editor, target, value) }
        sources.forEach { editor.remove(it) }
        check(editor.commit()) { "Aktivitätsschlüssel konnten nicht migriert werden" }
        return sources.size
    }

    private fun isWritableValue(value: Any?): Boolean = when (value) {
        is String, is Int, is Long, is Float, is Boolean -> true
        is Set<*> -> value.all { it is String }
        else -> false
    }

    private fun put(editor: SharedPreferences.Editor, key: String, value: Any) {
        when (value) {
            is String -> editor.putString(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> throw IllegalStateException("Unsupported activity preference value")
        }
    }
}

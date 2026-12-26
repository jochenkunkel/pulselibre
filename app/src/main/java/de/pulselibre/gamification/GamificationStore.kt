package de.pulselibre.gamification

import android.content.Context
import android.content.SharedPreferences
import de.pulselibre.AppSettingsBackup

/**
 * Persistent local storage for gamification state. Backup/restore covers the same store through AppSettingsBackup.
 *
 * All reads/writes and controller read-modify-write transactions are serialized through [withLock], so concurrent
 * controllers or UI/background writes cannot overwrite each other (lost updates). The chunk key prefix is versioned
 * (`state_v3_…`); legacy `state_v1_…` chunks (state schema 1/2) are migrated atomically on load.
 */
internal class GamificationStore(context: Context) {
    private val appContext = context.applicationContext

    sealed interface Load {
        data object Empty : Load
        data class Loaded(val state: GamificationState) : Load
        data class Corrupt(val reason: String) : Load
    }

    fun load(): Load = synchronized(LOCK) {
        val preferences = appContext.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val current = readPrefix(preferences, KEY_PREFIX)
        if (current != null) return@synchronized current
        for (legacy in LEGACY_KEY_PREFIXES) {
            val old = readPrefix(preferences, legacy) ?: continue
            if (old is Load.Loaded) {
                // Technical migration to the current chunk prefix. If the commit fails, the old chunks stay valid
                // and the next load retries; the decoded state is still returned without data loss.
                saveLocked(old.state)
            }
            return@synchronized old
        }
        Load.Empty
    }

    fun save(state: GamificationState): Boolean = synchronized(LOCK) { saveLocked(state) }

    fun clear(): Boolean = synchronized(LOCK) {
        appContext.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** Serializes a read-modify-write transaction with every other gamification state operation in this process. */
    fun <T> withLock(block: () -> T): T = synchronized(LOCK) { block() }

    private fun saveLocked(state: GamificationState): Boolean {
        val chunks = try {
            GamificationStateChunks.split(GamificationStateCodec.encode(state))
        } catch (_: IllegalArgumentException) {
            return false
        }
        val edit = appContext.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().clear()
        chunks.forEachIndexed { index, chunk -> edit.putString(key(index), chunk) }
        return edit.commit()
    }

    private fun readPrefix(preferences: SharedPreferences, prefix: String): Load? {
        val keys = preferences.all.keys.filter { it.startsWith(prefix) }.sorted()
        if (keys.isEmpty()) return null
        val suffixes = keys.mapNotNull { it.removePrefix(prefix).toIntOrNull() }
        if (suffixes.size != keys.size || suffixes != suffixes.indices.toList()) {
            return Load.Corrupt("unvollständige oder ungültige Zustandsblöcke")
        }
        val chunks = keys.map { preferences.getString(it, null) ?: return Load.Corrupt("fehlender Zustandsblock") }
        return try {
            Load.Loaded(GamificationStateCodec.decode(GamificationStateChunks.join(chunks)))
        } catch (e: RuntimeException) {
            Load.Corrupt(e.message ?: "ungültiger Gamification-Zustand")
        }
    }

    companion object {
        const val STORE = "gamification"
        const val KEY_PREFIX = "state_v3_"
        /** Previous chunk prefixes kept read-compatible for technical migration of existing installations/backups. */
        val LEGACY_KEY_PREFIXES = listOf("state_v2_", "state_v1_")
        const val MAX_CHUNKS = GamificationStateChunks.MAX_CHUNKS
        private val LOCK = Any()
        fun key(index: Int): String = KEY_PREFIX + index.toString().padStart(3, '0')

        /** Process-wide lock shared by all [GamificationStore] instances (used by backup restore). */
        fun <T> withGlobalLock(block: () -> T): T = synchronized(LOCK) { block() }

        fun portableStoreIncluded(): Boolean = STORE in AppSettingsBackup.STORES
    }
}

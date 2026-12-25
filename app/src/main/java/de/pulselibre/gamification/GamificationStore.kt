package de.pulselibre.gamification

import android.content.Context
import de.pulselibre.AppSettingsBackup

/** Persistent local storage for gamification state. Backup/restore covers the same store through AppSettingsBackup. */
internal class GamificationStore(context: Context) {
    private val appContext = context.applicationContext

    sealed interface Load {
        data object Empty : Load
        data class Loaded(val state: GamificationState) : Load
        data class Corrupt(val reason: String) : Load
    }

    fun load(): Load {
        val preferences = appContext.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val keys = preferences.all.keys.filter { it.startsWith(KEY_PREFIX) }.sorted()
        if (keys.isEmpty()) return Load.Empty
        val suffixes = keys.mapNotNull { it.removePrefix(KEY_PREFIX).toIntOrNull() }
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

    fun save(state: GamificationState): Boolean {
        val chunks = try {
            GamificationStateChunks.split(GamificationStateCodec.encode(state))
        } catch (_: IllegalArgumentException) {
            return false
        }
        val edit = appContext.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().clear()
        chunks.forEachIndexed { index, chunk -> edit.putString(key(index), chunk) }
        return edit.commit()
    }

    fun clear(): Boolean = appContext.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().clear().commit()

    companion object {
        const val STORE = "gamification"
        const val KEY_PREFIX = "state_v1_"
        const val MAX_CHUNKS = GamificationStateChunks.MAX_CHUNKS
        fun key(index: Int): String = KEY_PREFIX + index.toString().padStart(3, '0')

        fun portableStoreIncluded(): Boolean = STORE in AppSettingsBackup.STORES
    }
}

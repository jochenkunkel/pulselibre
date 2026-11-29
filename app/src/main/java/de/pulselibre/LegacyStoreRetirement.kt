package de.pulselibre

import android.content.Context
import java.io.File

/**
 * #144 (owner decision 29.11.2026): `pulselibre_readings.db` may be dropped. It is only renamed after
 * [CirqaDatabase.ensureHistoricalStoreCopied] confirmed identical row counts in the canonical store, and the renamed copy
 * is kept for [GRACE_MS] before it is deleted. A fresh, empty legacy file may be created again by old code paths; it
 * holds no data and is retired the same way once it does.
 */
object LegacyStoreRetirement {
    const val NAME = "pulselibre_readings.db"
    const val GRACE_MS = 30L * 24 * 3_600_000L
    private const val SUFFIX = ".retired-"

    fun retire(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val db = context.getDatabasePath(NAME)
        if (!db.exists()) return false
        val target = File(db.parentFile, NAME + SUFFIX + nowMs)
        if (!db.renameTo(target)) return false
        listOf("-journal", "-wal", "-shm").forEach { File(db.path + it).delete() }
        return true
    }

    /** Deletes retired copies older than [GRACE_MS]; returns how many were removed. */
    fun purgeExpired(context: Context, nowMs: Long): Int {
        val dir = context.getDatabasePath(NAME).parentFile ?: return 0
        return dir.listFiles().orEmpty().count { f ->
            val at = retiredAt(f.name) ?: return@count false
            nowMs - at > GRACE_MS && f.delete()
        }
    }

    fun retiredAt(name: String): Long? =
        if (name.startsWith(NAME + SUFFIX)) name.removePrefix(NAME + SUFFIX).toLongOrNull() else null
}

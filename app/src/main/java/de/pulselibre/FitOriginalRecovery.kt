package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest

/**
 * After a database restore the FIT sources are back, but `verified_fit/<sha>.fit` of a source deleted in between is
 * not: backups hold the content only in `downloaded_files`. Without the original an activity cannot be type-checked
 * and therefore not deleted (S10, 05.12.). Re-create such files from the archived content, only when its SHA-256 and
 * length equal the registered source exactly, never for a source in the deletion ledger, never over an existing file.
 */
object FitOriginalRecovery {
    data class Source(val sha256: String, val bytes: Long)
    data class Result(val restored: Int, val missingContent: Int, val mismatched: Int)

    private val SHA = Regex("[0-9a-f]{64}")

    /** Pure core: [read] returns the archived content for a SHA-256 or null. */
    fun recover(root: File, sources: List<Source>, deleted: Set<String>, read: (String, Long) -> ByteArray?): Result {
        require(!java.nio.file.Files.isSymbolicLink(root.toPath())) { "FIT root is a symbolic link" }
        var restored = 0; var missing = 0; var mismatched = 0
        for (s in sources) {
            if (!SHA.matches(s.sha256) || s.sha256 in deleted) continue
            val target = File(root, "${s.sha256}.fit")
            if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) continue
            val content = read(s.sha256, s.bytes)
            if (content == null) { missing++; continue }
            if (content.size.toLong() != s.bytes || sha256(content) != s.sha256) { mismatched++; continue }
            if (!root.exists()) root.mkdirs()
            val tmp = File(root, "${s.sha256}.fit.recover")
            tmp.writeBytes(content)
            check(tmp.renameTo(target)) { "Could not place recovered FIT original" }
            File(root, "${s.sha256}.fit.discarded").delete()
            restored++
        }
        return Result(restored, missing, mismatched)
    }

    fun recover(context: Context, db: SQLiteDatabase): Result {
        val sources = db.rawQuery("SELECT source_sha256, file_bytes, relative_path FROM fit_sources", null).use { c ->
            buildList { while (c.moveToNext()) if (c.getString(2) == "verified_fit/${c.getString(0)}.fit") add(Source(c.getString(0), c.getLong(1))) }
        }
        val deleted = ActivityDataDeletion.sources(db).toSet()
        return recover(FitStorageSettings.fitRoot(context), sources, deleted) { sha, size -> readArchived(db, sha, size) }
    }

    private const val CHUNK = 256 * 1024

    private fun readArchived(db: SQLiteDatabase, sha: String, size: Long): ByteArray? {
        val stored = db.rawQuery("SELECT file_bytes FROM downloaded_files WHERE content_sha256=?", arrayOf(sha))
            .use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
        if (stored != size || size > Int.MAX_VALUE) return null
        val out = java.io.ByteArrayOutputStream(size.toInt())
        var offset = 0L
        while (offset < size) {
            db.rawQuery("SELECT substr(payload,?,?) FROM downloaded_files WHERE content_sha256=?",
                arrayOf((offset + 1).toString(), CHUNK.toString(), sha)).use { c ->
                if (!c.moveToFirst()) return null
                val part = c.getBlob(0) ?: return null
                if (part.isEmpty()) return null
                out.write(part); offset += part.size
            }
        }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

package de.pulselibre

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Durable before-image used to recover a cross-store restore interrupted between its commit phases. */
internal object DatabaseRestoreJournal {
    private const val SNAPSHOT_NAME = ".restore-rollback.zip"
    private const val MARKER_NAME = ".restore-pending"
    private const val MARKER_CONTENT = "de.pulselibre.restore-pending.v1\n"

    /** Restores the optional avatar from the verified rollback state. */
    fun restoreAvatarBeforeImage(context: Context, bytes: ByteArray?) {
        val avatar = File(context.filesDir, "profile_avatar.webp")
        if (bytes == null) {
            check(!avatar.exists() || avatar.delete()) { "Profilbild-Rücksicherung konnte nicht entfernt werden" }
        } else {
            val temporary = File(context.filesDir, "profile_avatar.rollback.tmp")
            try {
                FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
                check(temporary.renameTo(avatar)) { "Profilbild-Rücksicherung fehlgeschlagen" }
            } finally { temporary.delete() }
        }
    }

    /** Writes and validates the complete before-image, then atomically publishes the pending marker. */
    fun begin(context: Context): File {
        val directory = context.filesDir
        val marker = File(directory, MARKER_NAME)
        check(!marker.exists()) { "Eine vorherige Wiederherstellung muss zuerst abgeschlossen werden" }
        cleanOrphanedStagingFiles(directory)

        val temporary = File.createTempFile("restore-before-", ".zip", directory)
        try {
            FileOutputStream(temporary).use { output ->
                DatabaseBackup.writeRestoreBeforeImage(context, output)
                output.fd.sync()
            }
            FileInputStream(temporary).use { input -> DatabaseBackup.prepareRestore(context, input).close() }

            val snapshot = File(directory, SNAPSHOT_NAME)
            if (snapshot.exists()) check(snapshot.delete()) { "Alte Wiederherstellungsdatei kann nicht entfernt werden" }
            check(temporary.renameTo(snapshot)) { "Rollback-Snapshot kann nicht bereitgestellt werden" }

            val markerTemporary = File.createTempFile("restore-pending-", ".tmp", directory)
            try {
                FileOutputStream(markerTemporary).use { output ->
                    output.write(MARKER_CONTENT.toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                check(markerTemporary.renameTo(marker)) { "Wiederherstellungsstatus kann nicht gespeichert werden" }
            } finally {
                markerTemporary.delete()
            }
            return snapshot
        } finally {
            temporary.delete()
        }
    }

    /** Captures the current optional avatar for immediate rollback; the durable backup is in the restore archive. */
    fun captureAvatarBeforeImage(context: Context): ByteArray? =
        File(context.filesDir, "profile_avatar.webp").takeIf { it.isFile }?.readBytes()

    /** Cheap check without validation; [pendingSnapshot] does the verified read. */
    fun isPending(context: Context): Boolean = File(context.filesDir, MARKER_NAME).exists()

    /** Returns the verified marker's snapshot, or null when no interrupted restore is pending. */
    fun pendingSnapshot(context: Context): File? {
        val marker = File(context.filesDir, MARKER_NAME)
        if (!marker.exists()) {
            cleanOrphanedStagingFiles(context.filesDir)
            return null
        }
        check(marker.readText(Charsets.UTF_8) == MARKER_CONTENT) { "Wiederherstellungsstatus ist beschädigt" }
        return File(context.filesDir, SNAPSHOT_NAME).also {
            check(it.isFile && it.length() > 0) { "Rollback-Snapshot fehlt" }
        }
    }

    /** Removes the marker first; a leftover snapshot without a marker is harmless and replaced on the next restore. */
    fun complete(context: Context) {
        val marker = File(context.filesDir, MARKER_NAME)
        if (marker.exists()) check(marker.delete() && !marker.exists()) {
            "Wiederherstellungsstatus kann nicht abgeschlossen werden"
        }
        File(context.filesDir, SNAPSHOT_NAME).delete()
    }

    private fun cleanOrphanedStagingFiles(directory: File) {
        directory.listFiles().orEmpty().filter {
            it.name.startsWith("restore-before-") || it.name.startsWith("restore-pending-") || it.name == SNAPSHOT_NAME
        }.forEach { file -> check(file.delete() || !file.exists()) { "Temporäre Wiederherstellungsdatei kann nicht entfernt werden" } }
    }
}

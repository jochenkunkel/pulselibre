package de.pulselibre.backup

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Extracts a bounded archive containing only explicitly allowed flat entries. */
internal class BackupArchiveExtractor(
    private val allowedEntries: Set<String>,
    private val manifestEntry: String,
    private val maxEntryBytes: Long,
    private val maxUncompressedBytes: Long,
    private val maxManifestBytes: Long
) {
    fun extract(source: InputStream, directory: File): Map<String, File> {
        val allowed = allowedEntries + manifestEntry
        val files = linkedMapOf<String, File>()
        var totalBytes = 0L
        ZipInputStream(BufferedInputStream(source)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(!entry.isDirectory && entry.name in allowed) {
                    "Backup enthält einen unbekannten Dateieintrag"
                }
                require(entry.name !in files) { "Backup enthält doppelte Dateieinträge" }
                val target = File(directory, entry.name)
                var entryBytes = 0L
                FileOutputStream(target).use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        entryBytes += count
                        totalBytes += count
                        require(entryBytes <= maxEntryBytes && totalBytes <= maxUncompressedBytes) {
                            "Backup ist zu groß"
                        }
                        out.write(buffer, 0, count)
                    }
                }
                zip.closeEntry()
                files[entry.name] = target
            }
        }
        require(manifestEntry in files) { "Backup-Manifest fehlt" }
        require(files.getValue(manifestEntry).length() <= maxManifestBytes) { "Backup-Manifest ist zu groß" }
        return files
    }
}

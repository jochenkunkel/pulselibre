package de.pulselibre.backup

import de.pulselibre.MAX_ENTRY_BYTES
import de.pulselibre.MAX_LINE_BYTES
import de.pulselibre.MAX_RECORDS
import de.pulselibre.lowerHex
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class BackupJsonLinesMetadata(val records: Long, val bytes: Long, val sha256: String)

/** Streams validated UTF-8 JSON Lines into one ZIP entry and returns its integrity metadata. */
internal class BackupJsonLinesWriter(
    private val maxLineBytes: Int = MAX_LINE_BYTES,
    private val maxRecords: Long = MAX_RECORDS,
    private val maxEntryBytes: Long = MAX_ENTRY_BYTES
) {
    fun write(zip: ZipOutputStream, name: String, produce: ((String) -> Unit) -> Unit): BackupJsonLinesMetadata {
        zip.putNextEntry(ZipEntry(name))
        val digest = MessageDigest.getInstance("SHA-256")
        val writer = BufferedWriter(OutputStreamWriter(DigestOutputStream(zip, digest), Charsets.UTF_8))
        var records = 0L
        var bytes = 0L
        produce { line ->
            require(line.isNotBlank() && '\n' !in line && '\r' !in line) { "Ungültige JSONL-Daten" }
            val lineBytes = line.toByteArray(Charsets.UTF_8).size
            require(lineBytes <= maxLineBytes) { "Ein Datensatz überschreitet das Größenlimit" }
            records++
            bytes += lineBytes + 1
            require(records <= maxRecords && bytes <= maxEntryBytes) { "Datenbankbackup überschreitet das Größenlimit" }
            writer.write(line)
            writer.newLine()
        }
        writer.flush()
        zip.closeEntry()
        return BackupJsonLinesMetadata(records, bytes, digest.digest().lowerHex())
    }
}

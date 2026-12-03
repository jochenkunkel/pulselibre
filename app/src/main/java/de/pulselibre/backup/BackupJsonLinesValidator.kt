package de.pulselibre.backup

import de.pulselibre.MAX_LINE_BYTES
import de.pulselibre.MAX_RECORDS
import java.io.File

/** Streams a JSONL archive entry, applies shared record/line limits, and delegates schema validation by entry name. */
internal class BackupJsonLinesValidator(
    private val validateLine: (String, String) -> Unit,
    private val maxLineBytes: Int = MAX_LINE_BYTES,
    private val maxRecords: Long = MAX_RECORDS
) {
    fun validate(name: String, file: File): Long {
        var count = 0L
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                require(line.isNotBlank() && line.toByteArray(Charsets.UTF_8).size <= maxLineBytes) {
                    "Ungültige oder zu große Zeile in $name"
                }
                validateLine(name, line)
                count++
                require(count <= maxRecords) { "Zu viele Einträge in $name" }
            }
        }
        return count
    }
}

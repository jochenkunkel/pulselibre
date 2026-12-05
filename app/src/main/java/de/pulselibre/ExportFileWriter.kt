package de.pulselibre

import java.io.OutputStream

/**
 * Writes the complete CSV, including header for empty selections, as UTF-8, row by row: the whole file is never built
 * as one string in memory (30 days of 1 Hz data are millions of rows). Output is byte-identical to [exportRawCsv].
 */
fun writeRawExport(output: OutputStream, records: List<RawExportRecord>, window: ExportWindow) {
    val writer = output.bufferedWriter(Charsets.UTF_8)
    writer.write(RAW_EXPORT_HEADER); writer.write("\r\n")
    for (row in exportRows(records, window)) { writer.write(row); writer.write("\r\n") }
    writer.flush()
}

/** Consecutive slices of [window]; the last one ends exactly at the window end. */
internal fun exportChunks(window: ExportWindow, stepMs: Long): List<ExportWindow> {
    require(stepMs > 0)
    val out = ArrayList<ExportWindow>()
    var start = window.startInclusiveEpochMillis
    while (start < window.endExclusiveEpochMillis) {
        val end = minOf(window.endExclusiveEpochMillis, start + stepMs)
        out += ExportWindow(start, end); start = end
    }
    return out
}

/**
 * Streams the CSV slice by slice so only one slice of records is in memory (S10, 05.12.: a 30-day export ran out of
 * memory and left an empty file). Duplicates are dropped per slice; the key contains the measurement time, so this is
 * the same as dropping them over the whole window, and the output is byte-identical to [writeRawExport].
 * Returns the number of distinct records.
 */
internal fun writeChunkedExport(output: OutputStream, window: ExportWindow, stepMs: Long,
                                load: (ExportWindow) -> List<RawExportRecord>): Int {
    val writer = output.bufferedWriter(Charsets.UTF_8)
    writer.write(RAW_EXPORT_HEADER); writer.write("\r\n")
    var count = 0
    for (chunk in exportChunks(window, stepMs)) {
        val records = load(chunk).filter { it.measuredAtEpochMillis in chunk.startInclusiveEpochMillis until chunk.endExclusiveEpochMillis }
            .distinctBy { listOf(it.deviceId, it.metric, it.measuredAtEpochMillis.toString(), it.sampleId.orEmpty()).joinToString("\u0000") }
        count += records.size
        for (row in exportRows(records, chunk)) { writer.write(row); writer.write("\r\n") }
        writer.flush()
    }
    return count
}

package de.pulselibre

import android.content.Context
import org.json.JSONObject
import java.io.OutputStream

/** Result of one user-requested export read; malformed stored rows remain visible as a count. */
internal data class UnifiedExportReadResult(
    val recordsWritten: Int,
    val unreadableRows: Int
)

/** Typed boundary between the export screen and the existing historical/live storage path. */
internal fun interface UnifiedExportReadPort {
    fun write(output: OutputStream, window: ExportWindow): UnifiedExportReadResult
}

/** SQLite adapter for the existing CSV contract. It preserves raw values and explicitly tagged rollups. */
internal class DatabaseUnifiedExportReadPort(context: Context) : UnifiedExportReadPort {
    private val contextRef = context

    override fun write(output: OutputStream, window: ExportWindow): UnifiedExportReadResult {
        var unreadableRows = 0
        val written = CirqaDatabase(contextRef).use { db ->
            db.ensureHistoricalStoreCopied()
            db.importLegacyReadings()
            val legacy = db.legacyLines().mapNotNull { line ->
                try {
                    val item = JSONObject(line)
                    val time = item.getLong("measured_at_ms")
                    if (time < window.startInclusiveEpochMillis || time >= window.endExclusiveEpochMillis) null
                    else RawExportRecord(
                        deviceId = item.getString("device_id"), metric = item.getString("metric"),
                        measuredAtEpochMillis = time, value = item.getDouble("value"), unit = item.getString("unit"),
                        sampleId = item.optString("sample_id").ifEmpty { null },
                        receivedAtEpochMillis = if (item.isNull("received_at_ms")) null else item.getLong("received_at_ms"))
                } catch (_: Exception) {
                    unreadableRows++
                    null
                }
            }
            val table = UnifiedMeasurements(db.writableDatabase)
            // As in the activity list (#1004): a busy database must not fail a read-only export.
            table.refreshForRead()
            val compacted = ObservationRollups.forDisplay(db.readableDatabase, window.startInclusiveEpochMillis, window.endExclusiveEpochMillis)
                .map { r -> rollupExportRecord(r, "rollup", ObservationRollups.KINDS[r.metric] == ObservationRollups.Kind.COUNTER) } +
                LiveRollups.forDisplay(db.readableDatabase, window.startInclusiveEpochMillis, window.endExclusiveEpochMillis)
                    .map { r -> rollupExportRecord(r, "live-rollup", LiveRollups.KINDS[r.metric] == LiveRollups.Kind.COUNTER) }
            unreadableRows += table.unreadableLiveEvents().toInt()
            fun inChunk(c: ExportWindow) = { r: RawExportRecord ->
                r.measuredAtEpochMillis >= c.startInclusiveEpochMillis && r.measuredAtEpochMillis < c.endExclusiveEpochMillis
            }
            writeChunkedExport(output, window, 6L * 3_600_000L) { c ->
                legacy.filter(inChunk(c)) + table.records(c.startInclusiveEpochMillis, c.endExclusiveEpochMillis) + compacted.filter(inChunk(c))
            }
        }
        return UnifiedExportReadResult(written, unreadableRows)
    }
}

package de.pulselibre.backup

import de.pulselibre.CirqaDatabase
import de.pulselibre.LocalSyncCursor
import de.pulselibre.RawExportRecord
import org.json.JSONObject

/** Typed JSONL codec for the core reading and sync-cursor backup entries. */
internal class BackupCoreJsonLinesCodec {
    fun parseReading(line: String): RawExportRecord {
        val item = JSONObject(line)
        val record = RawExportRecord(
            deviceId = item.getString("device_id"), metric = item.getString("metric"),
            measuredAtEpochMillis = item.getLong("measured_at_ms"), value = item.getDouble("value"),
            unit = item.getString("unit"), sampleId = item.optString("sample_id").ifEmpty { null },
            receivedAtEpochMillis = if (!item.has("received_at_ms") || item.isNull("received_at_ms")) null
                else item.getLong("received_at_ms")
        )
        require(CirqaDatabase.isValidStoredReading(record)) { "Ungültiger Messwert im Backup" }
        return record
    }

    fun parseCursor(line: String): LocalSyncCursor {
        val item = JSONObject(line)
        val cursor = LocalSyncCursor(item.getString("device_id"), item.getLong("last_committed_ms"))
        require(cursor.deviceId.isNotBlank() && cursor.lastCommittedEpochMillis >= 0) {
            "Ungültiger Synchronisationsstand im Backup"
        }
        return cursor
    }

    fun encodeReading(record: RawExportRecord): String = JSONObject()
        .put("device_id", record.deviceId)
        .put("metric", record.metric)
        .put("measured_at_ms", record.measuredAtEpochMillis)
        .put("value", record.value)
        .put("unit", record.unit)
        .put("sample_id", record.sampleId ?: "")
        .put("received_at_ms", record.receivedAtEpochMillis ?: JSONObject.NULL)
        .toString()

    fun encodeCursor(cursor: LocalSyncCursor): String = JSONObject()
        .put("device_id", cursor.deviceId)
        .put("last_committed_ms", cursor.lastCommittedEpochMillis)
        .toString()
}

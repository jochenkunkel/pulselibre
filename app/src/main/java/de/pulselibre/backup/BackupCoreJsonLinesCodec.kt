package de.pulselibre.backup

import de.pulselibre.CirqaDatabase
import de.pulselibre.GenericObservationProvenance
import de.pulselibre.GenericObservationSourceKind
import de.pulselibre.LocalSyncCursor
import de.pulselibre.RawExportRecord
import de.pulselibre.StoredGenericObservationProvenance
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

    fun parseGenericProvenance(line: String): StoredGenericObservationProvenance {
        try {
            val item = JSONObject(line)
            val sourceKind = when (item.getString("source_kind")) {
                "LIVE" -> GenericObservationSourceKind.LIVE
                "HISTORY" -> GenericObservationSourceKind.HISTORY
                else -> throw IllegalArgumentException("Unbekannte generische Herkunftsart im Backup")
            }
            val provenance = GenericObservationProvenance(
                vendor = GenericObservationProvenance.normalizeOptional(item.nullableString("vendor")),
                protocol = GenericObservationProvenance.normalizeOptional(item.nullableString("protocol")),
                decoderVersion = GenericObservationProvenance.normalizeOptional(item.nullableString("decoder_version")),
                sourceKind = sourceKind,
                qualityCode = GenericObservationProvenance.normalizeOptional(item.nullableString("quality_code")),
                timeBasis = GenericObservationProvenance.normalizeOptional(item.nullableString("time_basis")),
                schemaVersion = item.getInt("schema_version"),
            )
            val stored = StoredGenericObservationProvenance(
                deviceId = item.getString("device_id"),
                metric = item.getString("metric"),
                measuredAtEpochMillis = item.getLong("measured_at_ms"),
                sampleId = item.getString("sample_id"),
                provenance = provenance,
            )
            require(stored.isValid()) { "Ungültige generische Provenienz im Backup" }
            return stored
        } catch (failure: org.json.JSONException) {
            throw IllegalArgumentException("Ungültige generische Provenienz im Backup", failure)
        }
    }

    fun encodeGenericProvenance(stored: StoredGenericObservationProvenance): String {
        require(stored.isValid()) { "Ungültige generische Provenienz" }
        val provenance = stored.provenance
        return JSONObject()
            .put("device_id", stored.deviceId)
            .put("metric", stored.metric)
            .put("measured_at_ms", stored.measuredAtEpochMillis)
            .put("sample_id", stored.sampleId)
            .put("vendor", provenance.vendor ?: JSONObject.NULL)
            .put("protocol", provenance.protocol ?: JSONObject.NULL)
            .put("decoder_version", provenance.decoderVersion ?: JSONObject.NULL)
            .put("source_kind", provenance.sourceKind.name)
            .put("quality_code", provenance.qualityCode ?: JSONObject.NULL)
            .put("time_basis", provenance.timeBasis ?: JSONObject.NULL)
            .put("schema_version", provenance.schemaVersion)
            .toString()
    }

    private fun JSONObject.nullableString(key: String): String? =
        if (!has(key) || isNull(key)) null else getString(key)
}

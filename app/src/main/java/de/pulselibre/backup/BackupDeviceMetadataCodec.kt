package de.pulselibre.backup

import de.pulselibre.FitHistoricalObservations
import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata
import de.pulselibre.RawDeviceMetadataRecord
import org.json.JSONObject

/** JSONL representation of persisted device metadata for backup and restore. */
internal class BackupDeviceMetadataCodec {
    fun parseFitMetadata(line: String): FitHistoricalObservations.DeviceMetadata {
        val item = JSONObject(line)
        return FitHistoricalObservations.DeviceMetadata(
            sourceFileSha256 = item.getString("source_sha256"),
            recordOrdinal = item.getInt("record_ordinal"),
            timestampEpochMillis = item.optionalLong("observed_at_ms"),
            deviceTypeCode = item.optionalInt("device_type_code"),
            manufacturerCode = item.optionalInt("manufacturer_code"),
            productCode = item.optionalInt("product_code"),
            softwareVersion = item.optionalDouble("software_version"),
            batteryVoltageVolts = item.optionalDouble("battery_voltage_volts"),
            batteryStatusCode = item.optionalInt("battery_status_code"),
            batteryLevelPercent = item.optionalInt("battery_level_percent")
        )
    }

    fun parseLiveMetadata(line: String): LiveDeviceMetadata {
        val item = JSONObject(line)
        val value = LiveDeviceMetadata(
            fieldKey = item.getString("field_key"),
            valueText = item.getString("value_text"),
            unit = item.optionalString("unit"),
            source = item.getString("source"),
            observedAtMs = item.getLong("observed_at_ms")
        )
        require(value.fieldKey.length in 1..64 && value.valueText.length in 1..256 &&
            (value.unit?.length?.let { len -> len in 1..16 } ?: true) &&
            value.source.length in 1..32 && value.observedAtMs >= 0) {
            "Ungültiger Live-Gerätemetadatenwert im Backup"
        }
        return value
    }

    fun parseRawMetadata(line: String): RawDeviceMetadataRecord {
        val item = JSONObject(line)
        return RawDeviceMetadataRecord(
            sourceSha256 = item.getString("source_sha256"),
            fileBytes = item.getLong("file_bytes"),
            verifiedAtEpochMillis = item.getLong("verified_at_ms"),
            parserVersion = item.getString("parser_version"),
            softwareVersion = item.optionalString("software_version"),
            massStorageMode = item.optionalBoolean("mass_storage_mode"),
            transferDirectionElementCount = item.getInt("transfer_direction_count")
        )
    }

    fun encodeFitMetadata(value: FitHistoricalObservations.DeviceMetadata): String = JSONObject()
        .put("source_sha256", value.sourceFileSha256)
        .put("record_ordinal", value.recordOrdinal)
        .put("observed_at_ms", value.timestampEpochMillis ?: JSONObject.NULL)
        .put("device_type_code", value.deviceTypeCode ?: JSONObject.NULL)
        .put("manufacturer_code", value.manufacturerCode ?: JSONObject.NULL)
        .put("product_code", value.productCode ?: JSONObject.NULL)
        .put("software_version", value.softwareVersion ?: JSONObject.NULL)
        .put("battery_voltage_volts", value.batteryVoltageVolts ?: JSONObject.NULL)
        .put("battery_status_code", value.batteryStatusCode ?: JSONObject.NULL)
        .put("battery_level_percent", value.batteryLevelPercent ?: JSONObject.NULL)
        .toString()

    /** Keep the existing field order so generated backup lines remain byte-for-byte stable. */
    fun encodeLiveMetadata(value: LiveDeviceMetadata): String = JSONObject()
        .put("field_key", value.fieldKey)
        .put("value_text", value.valueText)
        .put("source", value.source)
        .put("observed_at_ms", value.observedAtMs)
        .put("unit", value.unit ?: JSONObject.NULL)
        .toString()

    fun encodeRawMetadata(value: RawDeviceMetadataRecord): String = JSONObject()
        .put("source_sha256", value.sourceSha256)
        .put("file_bytes", value.fileBytes)
        .put("verified_at_ms", value.verifiedAtEpochMillis)
        .put("parser_version", value.parserVersion)
        .put("software_version", value.softwareVersion ?: JSONObject.NULL)
        .put("mass_storage_mode", value.massStorageMode ?: JSONObject.NULL)
        .put("transfer_direction_count", value.transferDirectionElementCount)
        .toString()

    private fun JSONObject.optionalLong(key: String): Long? =
        if (!has(key) || isNull(key)) null else getLong(key)

    private fun JSONObject.optionalInt(key: String): Int? =
        if (!has(key) || isNull(key)) null else getInt(key)

    private fun JSONObject.optionalDouble(key: String): Double? =
        if (!has(key) || isNull(key)) null else getDouble(key)

    private fun JSONObject.optionalString(key: String): String? =
        if (!has(key) || isNull(key)) null else getString(key)

    private fun JSONObject.optionalBoolean(key: String): Boolean? =
        if (!has(key) || isNull(key)) null else getBoolean(key)

}

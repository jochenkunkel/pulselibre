package de.pulselibre.database

import android.database.sqlite.SQLiteDatabase
import de.pulselibre.wearable.core.metadata.DeviceMetadataFields
import de.pulselibre.wearable.core.metadata.DeviceMetadataSources

/** Idempotently fills the latest-value projection from already stored FIT device metadata. */
internal object FitLiveMetadataBackfill {
    fun apply(db: SQLiteDatabase) {
        // Legacy fixtures and damaged databases may predate this table; an upgrade must stay safe.
        val hasFitMetadata = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'fit_device_metadata' LIMIT 1",
            null
        ).use { it.moveToFirst() }
        if (!hasFitMetadata) return
        val insert = db.compileStatement(
            """INSERT OR IGNORE INTO live_device_metadata
               (field_key, value_text, unit, source, observed_at_ms, stored_at_ms)
               VALUES (?, ?, ?, ?, ?, ?)"""
        )
        db.rawQuery(
            """SELECT observed_at_ms, software_version, battery_level_percent, battery_status_code
               FROM fit_device_metadata WHERE observed_at_ms IS NOT NULL ORDER BY observed_at_ms""", null
        ).use { rows ->
            while (rows.moveToNext()) {
                val at = rows.getLong(0)
                fun add(field: String, value: String?, unit: String?) {
                    if (value.isNullOrBlank()) return
                    insert.clearBindings()
                    insert.bindString(1, field)
                    insert.bindString(2, value.take(256))
                    if (unit == null) insert.bindNull(3) else insert.bindString(3, unit)
                    insert.bindString(4, DeviceMetadataSources.FIT_DEVICE_INFO)
                    insert.bindLong(5, at)
                    insert.bindLong(6, at)
                    insert.executeInsert()
                }
                add(DeviceMetadataFields.SOFTWARE_VERSION, if (rows.isNull(1)) null else rows.getString(1), null)
                add(DeviceMetadataFields.BATTERY_LEVEL, if (rows.isNull(2)) null else rows.getString(2), "%")
                add(DeviceMetadataFields.BATTERY_STATUS, if (rows.isNull(3)) null else rows.getString(3), null)
            }
        }
    }
}

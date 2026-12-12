package de.pulselibre

import de.pulselibre.wearable.core.metadata.DeviceMetadataSources

import de.pulselibre.wearable.core.metadata.DeviceMetadataFields

import android.database.sqlite.SQLiteDatabase
import de.pulselibre.database.FitLiveMetadataBackfill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FitLiveMetadataBackfillTest {
    @Test fun backfillsSupportedValuesIdempotentlyAndPreservesExistingRows() {
        val db = SQLiteDatabase.create(null)
        try {
            createLiveMetadataTable(db)
            db.execSQL(
                """CREATE TABLE fit_device_metadata(
                    observed_at_ms INTEGER,
                    software_version TEXT,
                    battery_level_percent TEXT,
                    battery_status_code TEXT
                )"""
            )
            db.execSQL(
                """INSERT INTO fit_device_metadata VALUES
                    (100, '1.2.3', '88', '2'),
                    (200, '', ' ', NULL),
                    (NULL, 'ignored', '50', '1')"""
            )
            db.execSQL(
                """INSERT INTO live_device_metadata
                    (field_key, value_text, unit, source, observed_at_ms, stored_at_ms)
                    VALUES (?, ?, NULL, ?, 100, 100)""",
                arrayOf(DeviceMetadataFields.SOFTWARE_VERSION, "existing", DeviceMetadataSources.FIT_DEVICE_INFO)
            )

            FitLiveMetadataBackfill.apply(db)
            FitLiveMetadataBackfill.apply(db)

            val rows = mutableMapOf<String, Triple<String, String?, Long>>()
            db.rawQuery(
                "SELECT field_key, value_text, unit, observed_at_ms, stored_at_ms FROM live_device_metadata",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    assertEquals(cursor.getLong(3), cursor.getLong(4))
                    rows[cursor.getString(0)] = Triple(
                        cursor.getString(1),
                        if (cursor.isNull(2)) null else cursor.getString(2),
                        cursor.getLong(3)
                    )
                }
            }
            assertEquals(3, rows.size)
            assertEquals(Triple("existing", null, 100L), rows[DeviceMetadataFields.SOFTWARE_VERSION])
            assertEquals(Triple("88", "%", 100L), rows[DeviceMetadataFields.BATTERY_LEVEL])
            assertEquals(Triple("2", null, 100L), rows[DeviceMetadataFields.BATTERY_STATUS])
        } finally {
            db.close()
        }
    }

    @Test fun safelySkipsLegacyDatabaseWithoutFitMetadataTable() {
        val db = SQLiteDatabase.create(null)
        try {
            createLiveMetadataTable(db)

            FitLiveMetadataBackfill.apply(db)

            db.rawQuery("SELECT 1 FROM live_device_metadata", null).use { assertFalse(it.moveToFirst()) }
            assertTrue(db.isOpen)
        } finally {
            db.close()
        }
    }

    private fun createLiveMetadataTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE live_device_metadata(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                field_key TEXT NOT NULL,
                value_text TEXT NOT NULL,
                unit TEXT,
                source TEXT NOT NULL,
                observed_at_ms INTEGER NOT NULL,
                stored_at_ms INTEGER NOT NULL,
                UNIQUE(field_key, source, observed_at_ms)
            )"""
        )
    }
}

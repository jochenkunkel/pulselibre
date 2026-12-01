package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.datenaggregation.Resolution
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class FineObservationRollupsTest {
    @Test fun fineBucketsSurviveValidatedBackupRestore() {
        val db = SQLiteDatabase.create(null)
        try {
            ObservationRollups.ensureSchema(db)
            FineObservationRollups.ensureSchema(db)
            db.execSQL("""INSERT INTO observation_fine_rollups
                (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
                 value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                VALUES ('band','heart_rate','bpm',5,0,300000,2,145,70,75,240000,75,1)""")
            val lines = mutableListOf<String>()
            RollupBackup.export(db, lines::add)
            assertTrue(lines.any { org.json.JSONObject(it).optString("k") == "f" })
            val parsed = RollupBackup.validateAll(lines.asSequence())
            db.execSQL("DELETE FROM observation_fine_rollups")
            RollupBackup.restore(db, parsed)
            val restored = FineObservationRollups.read(db, 0, 300001, Resolution.FIVE_MINUTES)
            assertEquals(1, restored.size)
            assertEquals(2L, restored.single().count)
            assertEquals(145.0, restored.single().sum, 0.00001)
            assertEquals(75.0, restored.single().lastValue, 0.00001)
        } finally {
            db.close()
        }
    }

    @Test fun partialReplayDoesNotErasePreviouslyStoredBucket() {
        val db = SQLiteDatabase.create(null)
        try {
            FineObservationRollups.ensureSchema(db)
            db.execSQL("""CREATE TABLE observations (
                device_id TEXT NOT NULL, metric TEXT NOT NULL, unit TEXT NOT NULL,
                measured_at_ms INTEGER NOT NULL, value REAL NOT NULL)""")
            db.execSQL("""INSERT INTO observation_fine_rollups
                (device_id,metric,unit,tier_minutes,bucket_start_ms,bucket_end_ms,
                 value_count,value_sum,value_min,value_max,last_ms,last_value,aggregation_version)
                VALUES ('band','heart_rate','bpm',5,0,300000,2,145,70,75,240000,75,1)""")
            // The original 00:00–00:05 bucket is no longer reconstructible.
            // A replay beginning at 00:02 must not delete its persisted copy.
            db.execSQL("""INSERT INTO observations
                (device_id,metric,unit,measured_at_ms,value)
                VALUES ('band','heart_rate','bpm',240000,75)""")
            FineObservationRollups.recompute(db, ZoneId.of("UTC"),
                120000, 600000, 600000, setOf(Resolution.FIVE_MINUTES))
            val preserved = FineObservationRollups.read(db, 0, 300001,
                Resolution.FIVE_MINUTES)
            assertEquals(1, preserved.size)
            assertEquals(2L, preserved.single().count)
            assertEquals(145.0, preserved.single().sum, 0.00001)
        } finally {
            db.close()
        }
    }

    @Test fun malformedFineBucketIsRejectedBeforeRestore() {
        val invalid = """{"k":"f","device":"band","metric":"heart_rate","unit":"bpm",
            "tier":5,"start":0,"end":300000,"n":0,"sum":0,"min":0,"max":0,
            "last":1000,"lastValue":0,"v":1}"""
        assertThrows(IllegalArgumentException::class.java) {
            RollupBackup.validateAll(sequenceOf(invalid))
        }
    }
}

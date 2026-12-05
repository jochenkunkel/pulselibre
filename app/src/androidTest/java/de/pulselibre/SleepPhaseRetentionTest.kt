package de.pulselibre

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class SleepPhaseRetentionTest {
    /**
     * Earlier UI tests can leave app background work holding the shared database open; deleting the file under such a
     * connection yields SQLITE_IOERR_SHORT_READ. Empty every table through a regular connection instead.
     */
    private fun emptyCirqaDatabase(context: android.content.Context) {
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name <> 'android_metadata'", null)
                .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            db.beginTransaction()
            try {
                tables.forEach { db.execSQL("DELETE FROM \"${it.replace("\"", "\"\"")}\"") }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    @Test fun removesExpiredSleepTransitionsOnlyAndKeepsBoundary() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        emptyCirqaDatabase(context)
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            val now = Instant.parse("2026-12-01T12:00:00Z").toEpochMilli()
            val cutoff = Instant.parse("2026-11-24T00:00:00Z").toEpochMilli()
            db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('band','sleep_level',?,2,'profile_code','sleep-old')", arrayOf(cutoff - 1))
            db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('band','sleep_level',?,3,'profile_code','sleep-boundary')", arrayOf(cutoff))
            db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('band','bpm',?,80,'bpm','pulse-old')", arrayOf(cutoff - 1))

            assertEquals(1L, SleepPhaseRetention.apply(db, ZoneId.of("UTC"), now, 7))
            assertEquals(cutoff, SleepPhaseRetention.cutoff(db))
            assertEquals(0L, db.rawQuery("SELECT COUNT(*) FROM observations WHERE sample_id='sleep-old'", null).use { it.moveToFirst(); it.getLong(0) })
            assertEquals(1L, db.rawQuery("SELECT COUNT(*) FROM observations WHERE sample_id='sleep-boundary'", null).use { it.moveToFirst(); it.getLong(0) })
            assertEquals(1L, db.rawQuery("SELECT COUNT(*) FROM observations WHERE sample_id='pulse-old'", null).use { it.moveToFirst(); it.getLong(0) })
        }
    }

    @Test fun activityDeleteFailsClosedWithoutProvenance() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        emptyCirqaDatabase(context)
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            val start = Instant.parse("2026-11-30T10:00:00Z").toEpochMilli()
            db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('band','activity_duration',?,1800,'s','activity-unproven')", arrayOf(start))
            assertEquals(ActivityDataDeletion.Result.MISSING_PROVENANCE,
                ActivityDataDeletion.delete(context, db, start))
            assertEquals(1L, db.rawQuery("SELECT COUNT(*) FROM observations WHERE sample_id='activity-unproven'", null).use { it.moveToFirst(); it.getLong(0) })
        }
    }

    @Test fun rebuildingMixedBucketKeepsOtherMeasurements() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        emptyCirqaDatabase(context)
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            ObservationRollups.ensureSchema(db)
            db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('band','heart_rate',10,80,'bpm','other'),('band','heart_rate',20,120,'bpm','activity')")
            val bucket = ActivityDataDeletion.Bucket(ObservationRollups.TABLE,"band","heart_rate","bpm",1,0,100,2,200.0,80.0,120.0,10,20,120.0,2)
            assertEquals(true, ActivityDataDeletion.isRebuildable(db, bucket))
            db.execSQL("DELETE FROM observations WHERE sample_id='activity'")
            ActivityDataDeletion.rebuild(db, bucket)
            db.rawQuery("SELECT value_count,value_sum,value_min,value_max,last_value FROM observation_rollups", null).use {
                it.moveToFirst()
                assertEquals(1L, it.getLong(0))
                for (column in 1..4) assertEquals(80.0, it.getDouble(column), 0.0)
            }
        }
    }

    @Test fun rebuildingRejectsMissingRawMeasurements() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        emptyCirqaDatabase(context)
        CirqaDatabase(context).use { helper ->
            val db = helper.writableDatabase
            ObservationRollups.ensureSchema(db)
            db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('band','heart_rate',10,80,'bpm','other')")
            val bucket = ActivityDataDeletion.Bucket(ObservationRollups.TABLE,"band","heart_rate","bpm",1,0,100,2,200.0,80.0,120.0,10,20,120.0,2)
            assertEquals(false, ActivityDataDeletion.isRebuildable(db, bucket))
        }
    }
}

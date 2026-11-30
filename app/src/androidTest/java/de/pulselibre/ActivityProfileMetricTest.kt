package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.ActivitiesView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ActivityProfileMetricTest {
    @Test fun oxygenIncludesTimestampedBandSamplesButNotOtherDevicesOrOrigins() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE observations(device_id TEXT, metric TEXT, measured_at_ms INTEGER)")
            db.execSQL("CREATE TABLE unified_measurements(origin TEXT, fit_message INTEGER, display_duplicate INTEGER, metric TEXT, measured_at_ms INTEGER, value REAL, device_id TEXT)")
            db.execSQL("INSERT INTO observations VALUES('band-a','activity_duration',1000)")
            db.execSQL("INSERT INTO unified_measurements VALUES ('band',269,0,'spo2',2000,96,'band-a'), ('band',269,0,'spo2',3000,98,'band-b'), ('live',269,0,'spo2',4000,95,'band-a'), ('band',269,1,'spo2',5000,96,'band-a'), ('band',269,0,'spo2',8000,97,'band-a'), ('band',20,0,'heart_rate',3000,120,'band-a')")
            val oxygen = ActivitiesView.readProfileMetric(db, 1000, 6000, "spo2_percent", "spo2", 1.0, 100.0, true)
            assertEquals(listOf(96.0), oxygen.map { it.value })
            val heart = ActivitiesView.readProfileMetric(db, 1000, 6000, "bpm", "heart_rate", 30.0, 240.0, false)
            assertEquals(listOf(120.0), heart.map { it.value })
        }
    }
}

package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import de.pulselibre.activities.DatabaseActivitiesReadPort
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ActivityProfileMetricTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun oxygenIncludesTimestampedBandSamplesButNotOtherDevicesOrOrigins() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE observations(device_id TEXT, metric TEXT, measured_at_ms INTEGER)")
            db.execSQL("CREATE TABLE unified_measurements(origin TEXT, fit_message INTEGER, display_duplicate INTEGER, metric TEXT, measured_at_ms INTEGER, value REAL, device_id TEXT)")
            db.execSQL("INSERT INTO observations VALUES('band-a','activity_duration',1000)")
            db.execSQL("INSERT INTO unified_measurements VALUES ('band',269,0,'spo2',2000,96,'band-a'), ('band',269,0,'spo2',3000,98,'band-b'), ('live',269,0,'spo2',4000,95,'band-a'), ('band',269,1,'spo2',5000,96,'band-a'), ('band',269,0,'spo2',8000,97,'band-a'), ('band',20,0,'heart_rate',3000,120,'band-a')")
            val oxygen = DatabaseActivitiesReadPort.readProfileMetric(db, 1000, 6000, "spo2_percent", "spo2", 1.0, 100.0, true)
            assertEquals(listOf(96.0), oxygen.map { it.value })
            val heart = DatabaseActivitiesReadPort.readProfileMetric(db, 1000, 6000, "bpm", "heart_rate", 30.0, 240.0, false)
            assertEquals(listOf(120.0), heart.map { it.value })
        }
    }

    @Test fun activitySnapshotKeepsMetricParityAndAcquiresOneDatabaseHelper() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activities-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                UnifiedMeasurements(db).ensureSchema()
                db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit) VALUES('band-a','activity_duration',1000,5,'s')")
                db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit) VALUES('band-a','activity_duration',7000,5,'s')")
                // This slice tests the query adapter against a controlled projection fixture. Production refresh is
                // separately preserved and invoked once per read; the prebuilt table here makes unrelated rebuild
                // details irrelevant to the read-port contract.
                db.execSQL("INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,fit_message) VALUES('band','band-a','heart_rate',2000,120,'bpm',20)")
                db.execSQL("INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,fit_message) VALUES('band','band-a','spo2',3000,97,'%',269)")
                db.execSQL("INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,fit_message) VALUES('band','band-a','heart_rate',7500,130,'bpm',20)")
            }
            var helperAcquisitions = 0
            val port = DatabaseActivitiesReadPort(
                context,
                helperFactory = { dbContext -> helperAcquisitions++; CirqaDatabase(dbContext) },
                refreshProjection = {}
            )
            // Hiding a band session keeps its row for the catalog merge but skips its profile queries.
            val snapshot = port.read { it.startMs == 7000L }

            assertEquals(1, helperAcquisitions)
            assertEquals(listOf(1000L, 7000L), snapshot.sessions.map { it.startMs })
            assertEquals(setOf(1000L), snapshot.profilesBySessionStart.keys)
            assertEquals(listOf(120.0), snapshot.profilesBySessionStart.getValue(1000L).heart.map { it.value })
            assertEquals(listOf(97.0), snapshot.profilesBySessionStart.getValue(1000L).oxygen.map { it.value })

            // The same fixture without an exclusion proves the skipped session had profile data to begin with.
            val all = port.read { false }
            assertEquals(2, helperAcquisitions)
            assertEquals(listOf(130.0), all.profilesBySessionStart.getValue(7000L).heart.map { it.value })
        } finally {
            root.deleteRecursively()
        }
    }
}

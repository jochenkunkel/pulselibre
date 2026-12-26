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

    @Test fun readBandSessionsKeepsDistinctSameStartDevicesMovingTimeAndTotalCalories() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activities-identity-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                UnifiedMeasurements(db).ensureSchema()
                val start = 1_800_000L
                fun insert(device: String, metric: String, value: Double) {
                    db.execSQL(
                        "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit) VALUES(?,'" + metric + "',?,?,'')",
                        arrayOf(device, start.toString(), value.toString())
                    )
                }
                insert("band-a", "activity_duration", 1_800.0)
                insert("band-a", "activity_moving_time", 1_200.0)
                insert("band-a", "activity_timer_time", 1_500.0)
                insert("band-a", "activity_calories", 300.0)
                insert("band-a", "activity_sport", 1.0)
                insert("band-b", "activity_duration", 2_400.0)
                insert("band-b", "activity_moving_time", 2_000.0)
                insert("band-b", "activity_calories", 450.0)
                insert("band-b", "activity_sport", 1.0)
            }
            val port = DatabaseActivitiesReadPort(
                context,
                helperFactory = { dbContext -> CirqaDatabase(dbContext) },
                refreshProjection = {},
            )
            val snapshot = port.read { false }
            assertEquals(2, snapshot.sessions.size)
            assertEquals(setOf("band-a", "band-b"), snapshot.sessions.map { it.sourceDeviceId }.toSet())
            val a = snapshot.sessions.first { it.sourceDeviceId == "band-a" }
            val b = snapshot.sessions.first { it.sourceDeviceId == "band-b" }
            assertEquals(1_800.0, a.durationSeconds, 0.0)
            assertEquals(1_200.0, a.movingSeconds!!, 0.0)
            assertEquals(1_500.0, a.timerSeconds!!, 0.0)
            assertEquals(300.0, a.calories!!, 0.0)
            assertEquals(2_400.0, b.durationSeconds, 0.0)
            assertEquals(2_000.0, b.movingSeconds!!, 0.0)
            assertEquals(450.0, b.calories!!, 0.0)
            assertEquals(setOf(a.sessionKey, b.sessionKey), snapshot.profilesBySessionKey.keys)
            assertEquals(setOf(a.sessionKey, b.sessionKey), snapshot.sessions.map { it.sessionKey }.toSet())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun readBandSessionsGroupsSameDeviceSameStartBySourceProvenance() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activities-provenance-").toFile()
        try {
            val context = IsolatedContext(base, root)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                val start = 1_810_000L
                val shaA = "a".repeat(64)
                val shaB = "b".repeat(64)
                fun source(sha: String) {
                    db.execSQL(
                        "INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,100,?,0,'test-decoder','test-profile')",
                        arrayOf(sha, "$sha.fit")
                    )
                }
                fun field(sha: String, metric: String, value: Double, sample: String, ordinal: Int) {
                    db.execSQL(
                        "INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('band',?,?,?,'s',?)",
                        arrayOf(metric, start.toString(), value.toString(), sample)
                    )
                    db.execSQL(
                        "INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version) VALUES(?,'band',?,?,?,?,18,7,'PROFILE_VALID','test-decoder')",
                        arrayOf(sample, metric, start.toString(), sha, ordinal.toString())
                    )
                }
                source(shaA)
                source(shaB)
                field(shaA, "activity_duration", 1_800.0, "a-duration", 2)
                field(shaA, "activity_sport", 1.0, "a-sport", 2)
                field(shaB, "activity_duration", 2_400.0, "b-duration", 3)
                field(shaB, "activity_sport", 2.0, "b-sport", 3)
                val sessions = DatabaseActivitiesReadPort.readBandSessions(db)
                assertEquals(2, sessions.size)
                assertEquals(setOf("$shaA:2", "$shaB:3"), sessions.map { it.sourceRecordId }.toSet())
                assertEquals(setOf(1_800.0, 2_400.0), sessions.map { it.durationSeconds }.toSet())
                assertEquals(setOf(1, 2), sessions.map { it.sport }.toSet())
                assertEquals(2, sessions.map { it.sessionKey }.toSet().size)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun sameStartSessionsKeepTheirOwnDeviceLapsAndProfileSamples() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "activities-laps-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val start = 1_820_000L
            val shaA = "a".repeat(64)
            val shaB = "b".repeat(64)
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                UnifiedMeasurements(db).ensureSchema()
                db.execSQL("INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,100,?,0,'test','test')", arrayOf(shaA, "$shaA.fit"))
                db.execSQL("INSERT INTO fit_sources(source_sha256,file_bytes,relative_path,validated_at_ms,decoder_version,profile_version) VALUES(?,100,?,0,'test','test')", arrayOf(shaB, "$shaB.fit"))
                fun field(device: String, sha: String, metric: String, value: Double, at: Long, sample: String) {
                    db.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES(?,?,?,?,'',?)", arrayOf(device, metric, at.toString(), value.toString(), sample))
                    db.execSQL("INSERT INTO fit_observation_provenance(sample_id,device_id,metric,measured_at_ms,source_sha256,record_ordinal,global_message_number,field_number,quality,decoder_version) VALUES(?,?,?,?,?,?,18,7,'PROFILE_VALID','test')", arrayOf(sample, device, metric, at.toString(), sha, "18"))
                }
                field("band-a", shaA, "activity_duration", 1_800.0, start, "a-dur")
                field("band-a", shaA, "activity_sport", 1.0, start, "a-sport")
                field("band-a", shaA, "lap_distance", 1_000.0, start + 60_000, "a-lap")
                field("band-b", shaB, "activity_duration", 2_400.0, start, "b-dur")
                field("band-b", shaB, "activity_sport", 2.0, start, "b-sport")
                field("band-b", shaB, "lap_distance", 2_000.0, start + 60_000, "b-lap")
                db.execSQL("INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,fit_message) VALUES('band','band-a','heart_rate',?,120,'bpm',20)", arrayOf((start + 30_000).toString()))
                db.execSQL("INSERT INTO unified_measurements(origin,device_id,metric,measured_at_ms,value,unit,fit_message) VALUES('band','band-b','heart_rate',?,150,'bpm',20)", arrayOf((start + 30_000).toString()))
            }
            val snapshot = DatabaseActivitiesReadPort(
                context,
                helperFactory = { CirqaDatabase(it) },
                refreshProjection = {},
            ).read { false }
            val a = snapshot.sessions.first { it.sourceDeviceId == "band-a" }
            val b = snapshot.sessions.first { it.sourceDeviceId == "band-b" }
            assertEquals(listOf(1_000.0), a.laps.map { it.values["lap_distance"] })
            assertEquals(listOf(2_000.0), b.laps.map { it.values["lap_distance"] })
            assertEquals(listOf(120.0), snapshot.profilesBySessionKey.getValue(a.sessionKey).heart.map { it.value })
            assertEquals(listOf(150.0), snapshot.profilesBySessionKey.getValue(b.sessionKey).heart.map { it.value })
        } finally {
            root.deleteRecursively()
        }
    }
}

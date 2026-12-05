package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId
import java.time.ZonedDateTime

/** #810 step 3: the job is idempotent, picks up late imports and matches the raw values exactly. */
@RunWith(AndroidJUnit4::class)
class ObservationRollupsJobTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private fun ms(d: Int, h: Int, mi: Int = 0) = ZonedDateTime.of(2026, 11, d, h, mi, 0, 0, zone).toInstant().toEpochMilli()

    private fun db(): SQLiteDatabase = SQLiteDatabase.create(null).apply {
        execSQL("""CREATE TABLE observations (device_id TEXT NOT NULL, metric TEXT NOT NULL, measured_at_ms INTEGER NOT NULL,
            value REAL NOT NULL, unit TEXT NOT NULL, sample_id TEXT NOT NULL DEFAULT '', received_at_ms INTEGER,
            PRIMARY KEY(device_id, metric, measured_at_ms, sample_id))""")
    }
    private fun SQLiteDatabase.add(t: Long, v: Double, received: Long, metric: String = "heart_rate") =
        execSQL("INSERT INTO observations VALUES('cirqa-fit', ?, ?, ?, 'bpm', '', ?)", arrayOf<Any>(metric, t, v, received))
    private fun SQLiteDatabase.count(sql: String) = rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }

    @Test fun idempotentLateImportAndVerified() {
        val db = db()
        for (i in 0 until 120) db.add(ms(20, 8) + i * 60_000L, 60.0 + i % 30, ms(20, 12))
        db.add(ms(20, 9), 1.0, ms(20, 12), metric = "sleep_level") // codes are not rolled up
        val now = ms(22, 12)
        assertEquals(1, ObservationRollups.update(db, zone, now))
        val rows = db.count("SELECT COUNT(*) FROM observation_rollups")
        assertEquals(2L + 2L + 1L, rows) // hours 08 and 09, 3 h buckets 06–09 and 09–12, the day
        assertEquals(0, ObservationRollups.update(db, zone, now)) // nothing new: no work, no duplicates
        assertEquals(rows, db.count("SELECT COUNT(*) FROM observation_rollups"))
        // a late FIT import for that day recomputes it
        db.add(ms(20, 15), 150.0, now + 1_000)
        assertEquals(1, ObservationRollups.update(db, zone, now + 2_000))
        assertEquals(150.0, db.rawQuery("SELECT value_max FROM observation_rollups WHERE tier_hours = 24", null).use { it.moveToFirst(); it.getDouble(0) }, 0.0)
        assertTrue(ObservationRollups.verify(db, zone).isEmpty())
        assertEquals(0L, db.count("SELECT COUNT(*) FROM observation_rollups WHERE metric = 'sleep_level'"))
    }

    /** #859: after a time-zone change (travel), recomputed buckets must never overlap the stored ones and count no value twice. */
    @Test fun zoneChangeNeverStoresOverlappingBuckets() {
        val db = db()
        for (i in 0 until 120) db.add(ms(20, 8) + i * 60_000L, 60.0 + i % 30, ms(20, 12))
        val now = ms(22, 12)
        assertEquals(1, ObservationRollups.update(db, zone, now))
        db.add(ms(20, 15), 150.0, now + 1_000) // late import, then the device is in India (+05:30)
        ObservationRollups.update(db, ZoneId.of("Asia/Kolkata"), now + 2_000)
        for (tier in ObservationRollups.TIERS_HOURS) {
            assertEquals("overlapping $tier h buckets", 0L, db.count("""SELECT COUNT(*) FROM observation_rollups a JOIN observation_rollups b
                ON a.device_id=b.device_id AND a.metric=b.metric AND a.unit=b.unit AND a.tier_hours=b.tier_hours
                AND a.rowid<b.rowid AND a.bucket_start_ms<b.bucket_end_ms AND b.bucket_start_ms<a.bucket_end_ms
                WHERE a.tier_hours=$tier"""))
            assertTrue("$tier h counts a value twice",
                db.count("SELECT COALESCE(SUM(value_count),0) FROM observation_rollups WHERE tier_hours=$tier") <= 121L)
        }
    }

    /** #859: a disabled tier is not persisted again; the enabled ones are computed independently. */
    @Test fun disabledTiersAreNotPersisted() {
        val db = db()
        for (i in 0 until 120) db.add(ms(20, 8) + i * 60_000L, 60.0 + i % 30, ms(20, 12))
        assertEquals(1, ObservationRollups.update(db, zone, ms(22, 12), tiers = setOf(24)))
        assertEquals(0L, db.count("SELECT COUNT(*) FROM observation_rollups WHERE tier_hours <> 24"))
        assertEquals(120L, db.count("SELECT value_count FROM observation_rollups WHERE tier_hours = 24"))
        assertEquals(0, ObservationRollups.update(db, zone, ms(22, 12) + 1, tiers = emptySet()))
        assertEquals(1L, db.count("SELECT COUNT(*) FROM observation_rollups"))
    }
}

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
}

package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

/** #810 L1–L3: live rollups (incl. HRV from RR), thinning only with a retention, display, diagnostics, backup round trip. */
@RunWith(AndroidJUnit4::class)
class LiveThinningTest {
    private val zone = ZoneId.systemDefault()
    private val now = System.currentTimeMillis()
    // noon 20 days ago: the test hour never crosses midnight
    private val old = Instant.ofEpochMilli(now - 20L * 86_400_000L).atZone(zone).toLocalDate().atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun reading(ms: Long, service: Int, field: String, value: Number) =
        """{"schema":1,"type":"reading","received_at_utc":"${Instant.ofEpochMilli(ms)}","service":$service,"$field":$value}"""
    private fun diagnostic(ms: Long) = """{"schema":1,"type":"attempt_start","received_at_utc":"${Instant.ofEpochMilli(ms)}","number":1}"""

    private fun SQLiteDatabase.count(sql: String) = rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }

    @Test fun liveRollupsThinningAndBackup() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "live-thin-").toFile()
        val context = isolated(base, root)
        try {
            CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                (0 until 60).forEach { i -> assertTrue(db.insertLine(reading(old + i * 60_000L, 6, "bpm", 60 + i % 20))) }
                (0 until 60).forEach { i -> assertTrue(db.insertLine(reading(old + i * 4_000L + 500, 12, "rr_ms", if (i % 2 == 0) 800 else 820))) }
                assertTrue(db.insertLine(diagnostic(old)))
                assertTrue(db.insertLine(reading(now - 2 * 3_600_000L, 6, "bpm", 72))) // recent: stays raw
                val w = db.writableDatabase
                UnifiedMeasurements(w).refresh()
                LiveRollups.update(w, zone, now)
                assertEquals(60L, w.count("SELECT value_count FROM live_rollups WHERE metric = 'bpm' AND tier_hours = 24 AND bucket_start_ms <= $old ORDER BY bucket_start_ms DESC LIMIT 1"))
                assertTrue("no HRV", w.count("SELECT COUNT(*) FROM live_rollups WHERE metric = '${LiveRollups.RMSSD}'") > 0)
                assertTrue("RR readings are retained as interval aggregates",
                    w.count("SELECT COUNT(*) FROM live_rollups WHERE metric = 'rr_ms'") > 0)
                val oldDayStart = ObservationRollups.bucketStart(old, 24, zone)
                w.execSQL("UPDATE live_rollups SET aggregation_version=1 WHERE metric='bpm' AND tier_hours=24 AND bucket_start_ms=?",
                    arrayOf(oldDayStart))
                assertTrue(LiveRollups.update(w, zone, now) >= 1)
                assertEquals(LiveRollups.AGGREGATION_VERSION.toLong(),
                    w.count("SELECT aggregation_version FROM live_rollups WHERE metric='bpm' AND tier_hours=24 AND bucket_start_ms=$oldDayStart"))
                w.execSQL("UPDATE live_rollups SET last_ms=last_ms+1 WHERE metric='bpm' AND tier_hours=24 AND bucket_start_ms=?",
                    arrayOf(oldDayStart))
                assertTrue(LiveRollups.verify(w, zone, oldDayStart, ObservationRollups.bucketEnd(oldDayStart, 24, zone), now).isNotEmpty())
                val badRollup = LiveRollups.thinWithReport(w, zone, now, ObservationRollups.Retention(7, 30, 365), emptyList())
                assertEquals("rollup-verification", badRollup.blocker)
                assertEquals(121L, w.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
                w.execSQL("UPDATE live_rollups SET aggregation_version=1 WHERE metric='bpm' AND tier_hours=24 AND bucket_start_ms=?",
                    arrayOf(oldDayStart))
                assertTrue(LiveRollups.update(w, zone, now) >= 1)

                // Readings with unknown or nonnumeric payload fields cannot be safely represented by the rollups.
                assertTrue(db.insertLine(reading(old, 6, "bpm", 70).dropLast(1) + ",\"unmapped\":1}"))
                assertFalse(LiveRetentionProtection.allEventsRepresentableBefore(w, now - 7L * 86_400_000L))
                w.delete("events", "payload_json LIKE '%unmapped%'", null)
                assertTrue(db.insertLine(reading(old + 1, 6, "bpm", 70).replace("\"bpm\":70", "\"bpm\":\"70\"")))
                assertFalse(LiveRetentionProtection.allEventsRepresentableBefore(w, now - 7L * 86_400_000L))
                w.delete("events", "payload_json LIKE ?", arrayOf("%${Instant.ofEpochMilli(old + 1)}%"))
                val mismatchedAt = old + 2
                assertTrue(db.insertLine(reading(mismatchedAt, 6, "bpm", 70)))
                w.execSQL("UPDATE events SET dashboard_time=? WHERE payload_json LIKE ?", arrayOf(
                    CirqaDatabase.timeKey(Instant.ofEpochMilli(mismatchedAt + 1_000L)),
                    "%${Instant.ofEpochMilli(mismatchedAt)}%"))
                assertFalse(LiveRetentionProtection.allEventsRepresentableBefore(w, now - 7L * 86_400_000L))
                w.delete("events", "payload_json LIKE ?", arrayOf("%${Instant.ofEpochMilli(mismatchedAt)}%"))
                UnifiedMeasurements(w).refresh()
                LiveRollups.update(w, zone, now)

                // default retention: nothing goes
                assertEquals(0, LiveRollups.thin(w, zone, now, ObservationRollups.Retention(0, 30, 365), emptyList()))
                assertEquals(121L, w.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
                // #859: activity-overlapping local days stay raw, other days can be thinned.
                val activityStart = ObservationRollups.bucketStart(old, 24, zone) + 60_000L
                val protectedReport = LiveRollups.thinWithReport(w, zone, now, ObservationRollups.Retention(7, 30, 365),
                    listOf(activityStart to (activityStart + 30 * 60_000L)))
                assertEquals(0, protectedReport.deletedEvents)
                assertEquals(1, protectedReport.protectedWindows)
                assertEquals("activity-window", protectedReport.blocker)
                assertEquals(121L, w.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
                assertEquals(ObservationRollups.bucketStart(old, 24, zone), LiveRollups.liveCutoff(w))
                val fitActivityStart = ObservationRollups.bucketStart(old, 24, zone) + 60 * 60_000L
                w.execSQL("INSERT INTO observations(device_id,metric,measured_at_ms,value,unit,sample_id) VALUES('fit','activity_duration',?,600,'s','activity')",
                    arrayOf(fitActivityStart))
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"${Instant.ofEpochMilli(fitActivityStart)}","code":3}"""))
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"${Instant.ofEpochMilli(fitActivityStart + 600_000L)}","code":4}"""))
                assertTrue(db.insertLine("""{"schema":1,"type":"band_activity","received_at_utc":"invalid-time","code":3}"""))
                val protected = LiveRetentionProtection.fromDatabase(w, emptyList(), zone)
                assertTrue(protected.any { it.first == 0L && it.second == Long.MAX_VALUE })
                assertEquals(0, LiveRollups.thin(w, zone, now, ObservationRollups.Retention(7, 30, 365), protected))
                assertEquals(121L, w.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
                // Invalid status timestamps fail closed. Once that malformed record is removed and the saved
                // activity is deleted, completed status history alone must not pin live retention forever.
                w.delete("events", "kind='band_activity' AND received_at_utc='invalid-time'", null)
                w.delete("observations", "metric='activity_duration'", null)
                val completedStatusHistory = LiveRetentionProtection.fromDatabase(w, emptyList(), zone, now)
                assertTrue(completedStatusHistory.isEmpty())
                assertEquals(120, LiveRollups.thin(w, zone, now, ObservationRollups.Retention(7, 30, 365), completedStatusHistory))
                assertEquals(1L, w.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM unified_measurements WHERE origin = 'live' AND measured_at_ms < $now - 86400000"))
                UnifiedMeasurements(w).refresh()
                LiveRollups.update(w, zone, now + 1_000) // must not wipe the thinned day
                assertTrue(LiveRollups.forDisplay(w, old - 86_400_000L, now).isNotEmpty())

                // diagnostics: 7 days, readings/other kinds untouched
                assertEquals(1, DiagnosticEventRetention.apply(w, 7, now))
                assertEquals(1L, w.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
            }
            val day = DashboardDay(Instant.ofEpochMilli(old).atZone(zone).toLocalDate(), zone)
            val oldDayPulse = DashboardDayReader(context).read(DashboardMeasurement.PULSE, day, Instant.ofEpochMilli(now))
            assertEquals(60, oldDayPulse.count)
            assertEquals(70L, oldDayPulse.points.single().value)
            assertEquals(listOf(60), oldDayPulse.aggregateResolutionsMinutes)
            assertEquals(1, oldDayPulse.aggregatePeriods.size)
            assertEquals(60, java.time.Duration.between(oldDayPulse.aggregatePeriods.single().first,
                oldDayPulse.aggregatePeriods.single().second).toMinutes())
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { DatabaseBackup.restore(context, it) }
            CirqaDatabase(context).use { db ->
                val r = db.readableDatabase
                assertTrue(LiveRollups.liveCutoff(r) > 0L)
                assertEquals(1L, r.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
            }
        } finally { root.deleteRecursively() }
    }

    private fun isolated(base: Context, root: File): Context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}

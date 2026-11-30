package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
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
                assertEquals(0L, w.count("SELECT COUNT(*) FROM live_rollups WHERE metric = 'rr_ms'"))

                // default retention: nothing goes
                assertEquals(0, LiveRollups.thin(w, zone, now, ObservationRollups.Retention(0, 30, 365)))
                assertEquals(121L, w.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
                // 7 days: the old hour goes, rollups and the recent reading stay
                assertEquals(120, LiveRollups.thin(w, zone, now, ObservationRollups.Retention(7, 30, 365)))
                assertEquals(1L, w.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
                assertEquals(0L, w.count("SELECT COUNT(*) FROM unified_measurements WHERE origin = 'live' AND measured_at_ms < $now - 86400000"))
                assertTrue(LiveRollups.liveCutoff(w) > old)
                UnifiedMeasurements(w).refresh()
                LiveRollups.update(w, zone, now + 1_000) // must not wipe the thinned day
                val shown = LiveRollups.forDisplay(w, old - 86_400_000L, now)
                assertEquals(60L, shown.filter { it.metric == "bpm" }.sumOf { it.count })
                assertTrue(shown.all { it.tierHours == 1 })

                // diagnostics: 7 days, readings/other kinds untouched
                assertEquals(1, DiagnosticEventRetention.apply(w, 7, now))
                assertEquals(1L, w.count("SELECT COUNT(*) FROM events WHERE kind = 'reading'"))
            }
            val backup = ByteArrayOutputStream().also { DatabaseBackup.write(context, it) }.toByteArray()
            DatabaseBackup.prepareRestore(context, ByteArrayInputStream(backup)).use { DatabaseBackup.restore(context, it) }
            CirqaDatabase(context).use { db ->
                val r = db.readableDatabase
                assertTrue("live cutoff lost", LiveRollups.liveCutoff(r) > old)
                assertEquals(60L, LiveRollups.forDisplay(r, old - 86_400_000L, now).filter { it.metric == "bpm" }.sumOf { it.count })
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

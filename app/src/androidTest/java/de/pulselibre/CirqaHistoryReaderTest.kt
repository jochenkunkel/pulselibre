package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CirqaHistoryReaderTest {
    @Test fun returnsOnlyValidStoredReadingsInsideRollingWindowInTimeOrder() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "history-reader-test-").toFile()
        val context = isolatedContext(base, root)
        val now = Instant.parse("2026-11-17T12:00:00Z")
        fun row(time: Instant, service: Int, field: String, value: Int, type: String = "reading") =
            """{"schema":1,"type":"$type","received_at_utc":"$time","service":$service,"$field":$value}"""
        try {
            CirqaDatabase(context).use { db ->
                listOf(
                    // Keep the synthetic sample strictly inside [start, end); endpoint semantics
                    // are covered by dedicated range tests and must not affect this count fixture.
                    row(now.minusSeconds(1), 6, "bpm", 71),
                    row(now.minusSeconds(60), 19, "spo2_percent", 97),
                    row(now.minusSeconds(3600), 6, "bpm", 0),
                    row(now.minusSeconds(3600), 6, "bpm", 75),
                    row(now.minusSeconds(HistoryRange.DAY.duration.seconds + 2), 6, "bpm", 80),
                    row(now.plusSeconds(2), 19, "spo2_percent", 98),
                    row(now, 7, "steps", 20),
                    row(now, 6, "bpm", 90, "diagnostic")
                ).forEach { assertTrue(db.insertLine(it)) }
            }
            val snapshot = CirqaHistoryReader(context).read(HistoryRange.DAY, now)
            assertEquals(now.minus(HistoryRange.DAY.duration), snapshot.start)
            assertEquals(now, snapshot.end)
            val pulse = requireNotNull(snapshot.chartSeries?.get("heart_rate")) { "heart-rate histogram is missing" }
            assertEquals(2, pulse.count)
            assertEquals(1, pulse.buckets.size)
            assertEquals(73.0, pulse.buckets.single().median, 0.0)
            assertEquals(2, snapshot.liveHeartRateCount)
            assertEquals(0, snapshot.fitHeartRateCount)
            val oxygen = requireNotNull(snapshot.chartSeries.get("spo2")) { "SpO₂ histogram is missing" }
            assertEquals(1, oxygen.count)
            assertEquals(listOf(97.0), oxygen.buckets.map { it.median })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun existingVersionOneReadingsReceiveSortableKeys() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-migration-").toFile()
        val context = isolatedContext(base, root)
        try {
            SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("cirqa_measurements.db"), null).use { db ->
                db.execSQL("""CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, line_sha256 TEXT UNIQUE,
                    received_at_utc TEXT NOT NULL, kind TEXT NOT NULL, service INTEGER, payload_json TEXT NOT NULL)""")
                db.execSQL("""INSERT INTO events VALUES(1,'a','2026-11-17T12:00:00Z','reading',6,'{}'),
                    (2,'b','2026-11-17T12:00:00.001Z','reading',6,'{}')""")
                db.version = 1
            }
            CirqaDatabase(context).use { db ->
                assertEquals(2L, db.latestEventId())
                db.readableDatabase.rawQuery("SELECT id, dashboard_time FROM events ORDER BY dashboard_time DESC", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(2L, it.getLong(0))
                    assertEquals("2026-11-17T12:00:00.001000000Z", it.getString(1))
                    assertTrue(it.moveToNext())
                    assertEquals(1L, it.getLong(0))
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun dailyReaderRetainsExtremaAndCountsOnlyObservedMinutes() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "daily-reader-").toFile()
        val context = isolatedContext(base, root)
        val day = DashboardDay(java.time.LocalDate.of(2026, 11, 18), java.time.ZoneId.of("UTC"))
        fun row(seconds: Long, value: Int) =
            """{"schema":1,"type":"reading","received_at_utc":"${day.start.plusSeconds(seconds)}","service":6,"bpm":$value}"""
        try {
            val reader = DashboardDayReader(context)
            val metric = DashboardMeasurement.PULSE
            val now = day.start.plusSeconds(1_000)
            assertTrue(reader.read(metric, day, now).points.isEmpty())
            CirqaDatabase(context).use { db ->
                db.insertLine(row(0, 80))
                assertEquals(1, reader.read(metric, day, now).count)
                listOf(row(-1, 100), row(1, 65), row(2, 113), row(3, 82),
                    row(3, 82).replace("{", "{ "), row(600, 0), row(900, 72), row(1001, 94))
                    .forEach { assertTrue(db.insertLine(it)) }
            }
            val series = reader.read(metric, day, now)
            // The whitespace variant is a distinct stored payload/record identity; equal time and value alone
            // never identify the same measurement (#1418 identity contract). Only an identical payload is a duplicate.
            assertEquals(6, series.count)
            assertEquals(2, series.minutesObserved)
            assertEquals(17, series.availableMinutes)
            assertEquals(0, series.duplicate)
            assertEquals(1, series.invalid)
            assertEquals(6, series.observations.size)
            assertEquals(listOf(65L, 113L, 82L, 72L), series.points.map { it.value })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun sevenDayHistoryUsesBoundedChartDataForLargeSyntheticWindows() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "history-perf-").toFile()
        val context = isolatedContext(base, root)
        val now = Instant.parse("2026-11-17T12:00:00Z")
        val size = 100_000
        try {
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                val insert = db.compileStatement("""INSERT INTO events
                    (line_sha256, received_at_utc, dashboard_time, kind, service, payload_json) VALUES (?, ?, ?, 'reading', ?, ?)""")
                db.beginTransaction()
                try {
                    repeat(size) { index ->
                        // Keep every generated point strictly inside the week window. The first
                        // point used to sit exactly on the exclusive end boundary.
                        val at = now.minusSeconds(index * 6L + 1L)
                        val service = if (index % 2 == 0) 6 else 19
                        val field = if (service == 6) "bpm" else "spo2_percent"
                        val value = if (service == 6) 65 + index % 35 else 90 + index % 11
                        val payload = """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$field":$value}"""
                        insert.clearBindings()
                        insert.bindString(1, java.lang.Long.toHexString(index.toLong() + 1).padStart(64, '0'))
                        insert.bindString(2, at.toString())
                        insert.bindString(3, CirqaDatabase.timeKey(at))
                        insert.bindLong(4, service.toLong())
                        insert.bindString(5, payload)
                        insert.executeInsert()
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            val reader = CirqaHistoryReader(context)
            fun measure(name: String, range: HistoryRange, offset: Int = 0): Pair<HistorySnapshot, Long> {
                val started = android.os.SystemClock.elapsedRealtime()
                val snapshot = reader.read(range, now, offset)
                val elapsedMs = android.os.SystemClock.elapsedRealtime() - started
                assertNotNull("$name chart result", snapshot.chartSeries)
                assertTrue("$name should finish under one minute with 100,000 synthetic readings; elapsed=${elapsedMs}ms", elapsedMs < 60_000)
                assertTrue(snapshot.heartRate.isEmpty() && snapshot.oxygen.isEmpty())
                assertTrue(snapshot.chartSeries.orEmpty().values.all { it.buckets.size <= 28 })
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(0,
                    android.os.Bundle().apply { putString("history_performance_$name", "${elapsedMs}ms") })
                android.util.Log.i("HistoryPerformanceTest", "$name elapsed_ms=$elapsedMs")
                return snapshot to elapsedMs
            }
            val week = measure("week_initial", HistoryRange.WEEK).first
            assertEquals(size / 2, week.chartSeries?.get("heart_rate")?.count)
            assertEquals(size / 2, week.chartSeries?.get("spo2")?.count)
            CirqaDatabase(context).use { helper ->
                val plan = helper.readableDatabase.rawQuery(
                    "EXPLAIN QUERY PLAN SELECT metric, measured_at_ms FROM unified_measurements WHERE measured_at_ms >= ? AND measured_at_ms <= ?",
                    arrayOf(now.minus(HistoryRange.WEEK.duration).toEpochMilli().toString(), now.toEpochMilli().toString())
                ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(3)) } }
                assertTrue("history time window should use its index: $plan", plan.any { "unified_measurements_by_time" in it })
                val db = helper.writableDatabase
                db.beginTransaction()
                try {
                    UnifiedMeasurements.clearDerived(db)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            val day = measure("day_initial_cold", HistoryRange.DAY).first
            assertTrue("today's synthetic heart-rate rows must appear", (day.chartSeries?.get("heart_rate")?.count ?: 0) > 0)
            assertTrue("today's synthetic SpO₂ rows must appear", (day.chartSeries?.get("spo2")?.count ?: 0) > 0)
            val previousDay = measure("previous_day", HistoryRange.DAY, offset = 1).first
            assertTrue("previous day's synthetic rows must appear", (previousDay.chartSeries?.get("heart_rate")?.count ?: 0) > 0)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun isolatedContext(base: Context, root: File) = object : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int,
            factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory)
    }
}

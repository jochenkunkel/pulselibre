package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TrendCardReadPortTest {
    private class CountingContext(base: Context, private val root: File) : ContextWrapper(base) {
        var databaseOpens = 0
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase {
            databaseOpens++
            return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        }
    }

    private fun reading(at: String, service: Int, field: String, value: Long) =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$field":$value}"""

    @Test fun batchedTrendReadUsesOneDatabaseOpenAndPreservesMetricWindows() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "trend-read-port-").toFile()
        try {
            val context = CountingContext(base, root)
            CirqaDatabase(context).use { db ->
                db.insertLine(reading("2026-11-17T10:00:00Z", 6, "resting_bpm", 60))
                db.insertLine(reading("2026-11-18T10:00:00Z", 7, "steps", 2500)) // today: atlas only
                db.insertLine(reading("2026-11-19T00:00:00Z", 7, "steps", 3000)) // exclusive end
                // Preserve both predicates from the prior narrow and wide SQL reads when legacy rows disagree.
                db.writableDatabase.execSQL(
                    "INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json) VALUES(?, ?, ?, 'reading', 7, ?)",
                    arrayOf("trend-event-before-dashboard-after", "2026-11-17T23:59:00Z",
                        CirqaDatabase.timeKey(Instant.parse("2026-11-18T00:00:00Z")),
                        reading("2026-11-17T23:59:00Z", 7, "steps", 111))
                )
                db.writableDatabase.execSQL(
                    "INSERT INTO events(line_sha256, received_at_utc, dashboard_time, kind, service, payload_json) VALUES(?, ?, ?, 'reading', 7, ?)",
                    arrayOf("trend-event-after-dashboard-before", "2026-11-18T00:00:00Z",
                        CirqaDatabase.timeKey(Instant.parse("2026-11-17T23:59:00Z")),
                        reading("2026-11-18T00:00:00Z", 7, "steps", 222))
                )
            }
            context.databaseOpens = 0

            val result = DatabaseTrendCardReadPort(context).read(
                TrendCardReadRequest(
                    historyStart = Instant.parse("2026-11-17T00:00:00Z"),
                    completeDaysEnd = Instant.parse("2026-11-18T00:00:00Z"),
                    stepsWithTodayEnd = Instant.parse("2026-11-19T00:00:00Z"),
                    bandWeekStartMs = Instant.parse("2026-11-12T00:00:00Z").toEpochMilli(),
                    bandWeekEndMs = Instant.parse("2026-11-18T00:00:00Z").toEpochMilli()
                )
            )

            assertEquals(1, context.databaseOpens)
            assertEquals(listOf(60.0), result.restingPulseRows.map { it.second })
            assertEquals(emptyList<Double>(), result.stepsRows.map { it.second })
            assertEquals(listOf(2500.0, 111.0, 222.0), result.stepsWithTodayRows.map { it.second }.sorted())
            assertEquals(emptyList<Double>(), result.stressRows.map { it.second })
            assertEquals(emptyList<MonitoringDailyTotals.Sample>(), result.activeCalories)
            assertEquals(emptyList<Double>(), result.moderateMinutes.map { it.second })
            assertEquals(emptyList<Double>(), result.vigorousMinutes.map { it.second })

            // Compare against the old daily-reader path on the same SQLite rows and both windows.
            val zone = java.time.ZoneOffset.UTC
            val firstDay = Instant.parse("2026-11-17T00:00:00Z").atZone(zone).toLocalDate()
            val today = Instant.parse("2026-11-18T00:00:00Z").atZone(zone).toLocalDate()
            val oldReader = DailyValueReader(context)
            assertEquals(
                oldReader.read(DashboardMeasurement.RESTING_PULSE, firstDay, today, zone),
                DailyAggregation.group(result.restingPulseRows, zone, steps = false)
            )
            assertEquals(
                oldReader.read(DashboardMeasurement.STEPS, firstDay, today, zone),
                DailyAggregation.group(result.stepsRows, zone, steps = true)
            )
            assertEquals(
                oldReader.read(DashboardMeasurement.STEPS, firstDay, today.plusDays(1), zone),
                DailyAggregation.group(result.stepsWithTodayRows, zone, steps = true)
            )
            assertEquals("Batched read opens its helper once; old daily path opens once per window", 4, context.databaseOpens)
        } finally {
            root.deleteRecursively()
        }
    }
}

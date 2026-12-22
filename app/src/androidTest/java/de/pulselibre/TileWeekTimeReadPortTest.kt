package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TileWeekTimeReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    private fun reading(at: String, metric: DashboardMeasurement, value: Long) =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":${metric.service},"${metric.key}":$value}"""

    @Test fun oneRangeScanMatchesSevenInclusiveLegacyWindowsForGaugeAndCumulativeMetrics() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "tile-week-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val windows = (0L..6L).map { daysAgo ->
                val date = LocalDate.of(2026, 1, 2).minusDays(daysAgo)
                date.atTime(9, 30).atZone(ZoneOffset.UTC).toInstant() to
                    date.atTime(10, 30).atZone(ZoneOffset.UTC).toInstant()
            }
            CirqaDatabase(context).use { db ->
                listOf(
                    reading("2026-01-02T09:29:00Z", DashboardMeasurement.STRESS, 10), // before window
                    reading("2026-01-02T09:30:00Z", DashboardMeasurement.STRESS, 20), // inclusive start
                    reading("2026-01-02T10:30:00Z", DashboardMeasurement.STRESS, 40), // inclusive end
                    reading("2026-01-01T10:00:00Z", DashboardMeasurement.STRESS, 50),
                    reading("2026-01-02T09:30:00Z", DashboardMeasurement.STEPS, 100),
                    reading("2026-01-02T10:00:00Z", DashboardMeasurement.STEPS, 200),
                    reading("2026-01-02T10:30:00Z", DashboardMeasurement.STEPS, 300),
                    reading("2026-01-02T10:31:00Z", DashboardMeasurement.STEPS, 999), // after window
                    reading("2026-01-01T10:00:00Z", DashboardMeasurement.STEPS, 50)
                ).forEach(db::insertLine)
            }

            fun batched(metric: DashboardMeasurement, cumulative: Boolean): Triple<List<Double>, Int, Boolean> {
                var matchingStatements = 0
                var dashboardIndexUsed = false
                val request = TileWeekTimeReadRequest(metric, cumulative, windows)
                val port = DatabaseTileWeekTimeReadPort(context) { dbContext ->
                    CirqaDatabase(dbContext).also { helper ->
                        val query = DatabaseTileWeekTimeReadPort.query(request)
                        dashboardIndexUsed = helper.readableDatabase.rawQuery(
                            "EXPLAIN QUERY PLAN ${query.first}", query.second
                        ).use { cursor ->
                            buildList { while (cursor.moveToNext()) add(cursor.getString(3)) }
                        }.any { it.contains("events_dashboard_time") }
                        helper.readableDatabase.setTraceCallback { sql ->
                            if (sql.contains("events") && sql.contains("kind = 'reading'")) matchingStatements++
                        }
                    }
                }
                return Triple(port.read(request), matchingStatements, dashboardIndexUsed)
            }

            val (stress, stressQueries, stressIndexUsed) = batched(DashboardMeasurement.STRESS, cumulative = false)
            val (steps, stepQueries, stepsIndexUsed) = batched(DashboardMeasurement.STEPS, cumulative = true)
            assertEquals(listOf(30.0, 50.0), stress)
            assertEquals(listOf(300.0, 50.0), steps)
            assertEquals(1, stressQueries)
            assertEquals(1, stepQueries)
            assertTrue("The batched time-range join should use the existing dashboard-time index", stressIndexUsed && stepsIndexUsed)

            CirqaDatabase(context).use { helper ->
                val db = helper.readableDatabase
                var legacyQueries = 0
                db.setTraceCallback { sql -> if (sql.contains("events") && sql.contains("kind = 'reading'")) legacyQueries++ }
                assertEquals(stress, legacyRead(db, DashboardMeasurement.STRESS, cumulative = false, windows = windows))
                assertEquals(7, legacyQueries)
                legacyQueries = 0
                assertEquals(steps, legacyRead(db, DashboardMeasurement.STEPS, cumulative = true, windows = windows))
                assertEquals(7, legacyQueries)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun legacyRead(
        db: android.database.sqlite.SQLiteDatabase,
        metric: DashboardMeasurement,
        cumulative: Boolean,
        windows: List<Pair<Instant, Instant>>
    ): List<Double> = windows.mapNotNull { (from, to) ->
        val suffix = if (cumulative) " ORDER BY dashboard_time DESC LIMIT 1" else ""
        val values = ArrayList<Double>()
        db.rawQuery(
            """SELECT payload_json FROM events WHERE kind = 'reading' AND service = ? AND dashboard_time >= ? AND dashboard_time <= ?
               AND payload_json LIKE ?$suffix""",
            arrayOf(metric.service.toString(), CirqaDatabase.timeKey(from), CirqaDatabase.timeKey(to), "%\"${metric.key}\"%")
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val json = runCatching { org.json.JSONObject(cursor.getString(0)) }.getOrNull() ?: continue
                metric.value(json)?.let { values += it.toDouble() }
            }
        }
        values.takeIf { it.isNotEmpty() }?.let { if (cumulative) it.first() else it.average() }
    }
}

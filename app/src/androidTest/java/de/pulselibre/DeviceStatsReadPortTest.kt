package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceStatsReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun readerMapsTypedPortAndBuildsLocalDayRequest() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val now = Instant.parse("2026-12-22T01:15:00Z")
        var observed: DeviceStatsReadRequest? = null
        val first = Instant.parse("2026-12-20T08:00:00Z")
        val latest = Instant.parse("2026-12-22T01:14:00Z")
        val reader = DeviceStatsReader(context, DeviceStatsReadPort { request ->
            observed = request
            DeviceStatsReadResult(
                lastByService = mapOf(DeviceSource.PULSE.service to latest),
                readingsLastHour = 4,
                sessionsToday = 2,
                reconnectsToday = 1,
                totalEvents = 37,
                databaseBytes = 8192,
                firstReading = first
            )
        })

        val actual = reader.read(now, ZoneOffset.ofHours(2))

        assertNotNull(observed)
        assertEquals(DeviceSource.entries.map { it.service }, observed!!.services)
        assertEquals(now.minus(Duration.ofHours(1)), observed.hourStart)
        assertEquals(Instant.parse("2026-12-21T22:00:00Z"), observed.todayStart)
        assertEquals(latest, actual.lastBySource[DeviceSource.PULSE])
        assertEquals(null, actual.lastBySource[DeviceSource.OXYGEN])
        assertEquals(4, actual.readingsLastHour)
        assertEquals(2, actual.sessionsToday)
        assertEquals(1, actual.reconnectsToday)
        assertEquals(37L, actual.totalEvents)
        assertEquals(8192L, actual.databaseBytes)
        assertEquals(first, actual.firstReading)
    }

    @Test fun groupedDeviceStatsMatchPreviousQueriesAndReduceDatabaseStatements() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "device-stats-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val now = Instant.parse("2026-12-22T12:00:00Z")
            val todayStart = now.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant()
            CirqaDatabase(context).use { db ->
                repeat(1_200) { index ->
                    val at = now.minus(Duration.ofMinutes((index * 2L) + 1L))
                    val service = DeviceSource.entries[index % DeviceSource.entries.size].service
                    assertTrue(db.insertLine(reading(at, service, index.toLong())))
                }
                // Preserve the old lower-bound-only hour contract, including future-dated readings.
                assertTrue(db.insertLine(reading(now.plusSeconds(60), DeviceSource.PULSE.service, 99_999)))
                assertTrue(db.insertLine(event("session_start", todayStart.plusSeconds(1))))
                assertTrue(db.insertLine(event("session_start", todayStart.minusSeconds(1))))
                assertTrue(db.insertLine(event("reconnect_scheduled", todayStart.plusSeconds(2))))
                assertTrue(db.insertLine(event("other", now)))
            }

            val request = DeviceStatsReadRequest(
                services = DeviceSource.entries.map { it.service },
                hourStart = now.minus(Duration.ofHours(1)),
                todayStart = todayStart
            )
            val port = DatabaseDeviceStatsReadPort(context)

            // Warm both paths before recording medians. Timings are diagnostic, not a flaky pass/fail threshold.
            val expected = legacyRead(context, now, todayStart)
            var oneReadStatements = 0
            DatabaseDeviceStatsReadPort(context, queryObserver = { oneReadStatements++ }).read(request)
            assertEquals(5, oneReadStatements)
            val legacyNanos = ArrayList<Long>()
            val groupedNanos = ArrayList<Long>()
            repeat(7) {
                val oldStart = System.nanoTime()
                val old = legacyRead(context, now, todayStart)
                legacyNanos += System.nanoTime() - oldStart
                val newStart = System.nanoTime()
                val actual = port.read(request)
                groupedNanos += System.nanoTime() - newStart
                assertEquals(expected, actual)
            }

            val plan = helperFactoryForTest(context, request)
            assertTrue("Grouped MAX should use the existing dashboard-time index; plan=$plan", plan.any { it.contains("events_dashboard_time") })
            Log.i("DeviceStatsReadPortTest", "device stats warm diagnostic medians: old=${median(legacyNanos)}ns grouped=${median(groupedNanos)}ns; SQL statements 13->5; fixture=1201 readings")
        } finally {
            root.deleteRecursively()
        }
    }

    private fun helperFactoryForTest(context: Context, request: DeviceStatsReadRequest): List<String> {
        val args = request.services.map(Int::toString).toTypedArray()
        val placeholders = request.services.joinToString(",") { "?" }
        val sql = "SELECT service, MAX(dashboard_time) FROM events INDEXED BY events_dashboard_time WHERE kind = 'reading' AND service IN ($placeholders) GROUP BY service"
        return CirqaDatabase(context).use { helper ->
            helper.readableDatabase.rawQuery("EXPLAIN QUERY PLAN $sql", args).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(3)) }
            }
        }
    }

    private fun legacyRead(context: Context, now: Instant, todayStart: Instant): DeviceStatsReadResult =
        CirqaDatabase(context).use { helper ->
            val db = helper.readableDatabase
            val last = LinkedHashMap<Int, Instant?>()
            for (source in DeviceSource.entries) {
                last[source.service] = db.rawQuery(
                    "SELECT MAX(dashboard_time) FROM events WHERE kind = 'reading' AND service = ?",
                    arrayOf(source.service.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) runCatching { Instant.parse(cursor.getString(0)) }.getOrNull() else null
                }
            }
            var readingsLastHour = 0
            db.rawQuery("SELECT COUNT(*) FROM events WHERE kind = 'reading' AND dashboard_time >= ?", arrayOf(CirqaDatabase.timeKey(now.minus(Duration.ofHours(1))))).use {
                if (it.moveToFirst()) readingsLastHour = it.getInt(0)
            }
            var sessions = 0
            var reconnects = 0
            db.rawQuery("SELECT kind, COUNT(*) FROM events WHERE kind IN ('session_start','reconnect_scheduled') AND received_at_utc >= ? GROUP BY kind", arrayOf(todayStart.toString())).use { cursor ->
                while (cursor.moveToNext()) when (cursor.getString(0)) {
                    "session_start" -> sessions = cursor.getInt(1)
                    "reconnect_scheduled" -> reconnects = cursor.getInt(1)
                }
            }
            var total = 0L
            db.rawQuery("SELECT COUNT(*) FROM events", null).use { if (it.moveToFirst()) total = it.getLong(0) }
            var first: Instant? = null
            db.rawQuery("SELECT MIN(received_at_utc) FROM events WHERE kind = 'reading'", null).use {
                if (it.moveToFirst() && !it.isNull(0)) first = runCatching { Instant.parse(it.getString(0)) }.getOrNull()
            }
            DeviceStatsReadResult(last, readingsLastHour, sessions, reconnects, total,
                context.getDatabasePath("cirqa_measurements.db").length(), first)
        }

    private fun reading(at: Instant, service: Int, value: Long) =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"value":$value}"""

    private fun event(kind: String, at: Instant) =
        """{"schema":1,"type":"$kind","received_at_utc":"$at"}"""

    private fun median(values: List<Long>): Long = values.sorted()[values.size / 2]
}

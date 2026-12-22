package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NightOxygenEventReadPortTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    @Test fun nightReaderSendsWindowToTheEventPortAndConvertsSamples() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "night-oxygen-fake-port-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val now = Instant.parse("2026-12-21T12:00:00Z")
            var observed: NightOxygenEventReadRequest? = null
            val receivedAt = Instant.parse("2026-12-21T00:15:00Z")
            val reader = NightOxygenReader(context, NightOxygenEventReadPort { request ->
                observed = request
                listOf(NightOxygenEventSample(receivedAt, 97.8))
            })

            val night = reader.read(now, java.time.ZoneOffset.UTC)

            assertEquals(Instant.parse("2026-12-20T22:00:00Z"), observed?.dashboardStartInclusive)
            assertEquals(Instant.parse("2026-12-21T06:00:00Z"), observed?.dashboardEndExclusive)
            assertEquals(listOf(NocturnalOxygen.Sample(receivedAt, 97)), night.samples)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun dashboardWindowSelectionRetainsEventTimestampAndMatchesLegacyQuery() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "night-oxygen-read-").toFile()
        try {
            val context = IsolatedContext(base, root)
            val start = Instant.parse("2026-12-20T22:00:00Z")
            val end = Instant.parse("2026-12-21T06:00:00Z")
            val beforeWindow = event(start.minusSeconds(60), DashboardMeasurement.OXYGEN.service, 96)
            val afterWindow = event(end.plusSeconds(60), DashboardMeasurement.OXYGEN.service, 95)
            CirqaDatabase(context).use { db ->
                assertTrue(db.insertLine(event(start, DashboardMeasurement.OXYGEN.service, 98)))
                assertTrue(db.insertLine(beforeWindow))
                assertTrue(db.insertLine(afterWindow))
                assertTrue(db.insertLine(event(start.plusSeconds(120), DashboardMeasurement.OXYGEN.service, 97)))
                assertTrue(db.insertLine(event(start.plusSeconds(180), DeviceSource.PULSE.service, 94)))
                assertTrue(db.insertLine(event(start.plusSeconds(240), DashboardMeasurement.OXYGEN.service, 0)))
                // The old query selected by dashboard_time but returned received_at_utc verbatim.
                db.writableDatabase.execSQL(
                    "UPDATE events SET dashboard_time = ? WHERE received_at_utc = ? AND service = ?",
                    arrayOf<Any?>(CirqaDatabase.timeKey(start.plusSeconds(60)), start.minusSeconds(60).toString(), DashboardMeasurement.OXYGEN.service)
                )
                db.writableDatabase.execSQL(
                    "UPDATE events SET dashboard_time = ? WHERE received_at_utc = ? AND service = ?",
                    arrayOf<Any?>(CirqaDatabase.timeKey(end.minusSeconds(60)), end.plusSeconds(60).toString(), DashboardMeasurement.OXYGEN.service)
                )
                db.writableDatabase.execSQL(
                    "UPDATE events SET dashboard_time = ? WHERE received_at_utc = ? AND service = ?",
                    arrayOf<Any?>(CirqaDatabase.timeKey(end), start.plusSeconds(120).toString(), DashboardMeasurement.OXYGEN.service)
                )
            }

            val request = NightOxygenEventReadRequest(start, end)
            var statements = 0
            val actual = DatabaseNightOxygenEventReadPort(context, queryObserver = { statements++ }).read(request)
            // SQL has no ORDER BY, so parity is set-based; SQLite may enumerate rows by a different index.
            assertEquals(legacyRead(context, request).sortedBy { it.receivedAt }, actual.sortedBy { it.receivedAt })
            assertEquals(1, statements)
            assertEquals(
                listOf(
                    NightOxygenEventSample(start.minusSeconds(60), 96.0),
                    NightOxygenEventSample(start, 98.0),
                    NightOxygenEventSample(end.plusSeconds(60), 95.0)
                ),
                actual.sortedBy { it.receivedAt }
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private fun legacyRead(context: Context, request: NightOxygenEventReadRequest): List<NightOxygenEventSample> {
        val metric = DashboardMeasurement.OXYGEN
        return CirqaDatabase(context).use { helper ->
            val result = ArrayList<NightOxygenEventSample>()
            helper.readableDatabase.rawQuery(
                """SELECT payload_json FROM events WHERE kind = 'reading' AND service = ?
                   AND dashboard_time >= ? AND dashboard_time < ? AND payload_json LIKE ?""",
                arrayOf(metric.service.toString(), CirqaDatabase.timeKey(request.dashboardStartInclusive),
                    CirqaDatabase.timeKey(request.dashboardEndExclusive), "%\"${metric.key}\"%")
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val event = runCatching { org.json.JSONObject(cursor.getString(0)) }.getOrNull() ?: continue
                    val receivedAt = runCatching { Instant.parse(event.getString("received_at_utc")) }.getOrNull() ?: continue
                    metric.value(event)?.let { result += NightOxygenEventSample(receivedAt, it.toDouble()) }
                }
            }
            result
        }
    }

    private fun event(receivedAt: Instant, service: Int, percent: Int) =
        """{"schema":1,"type":"reading","received_at_utc":"$receivedAt","service":$service,"spo2_percent":$percent}"""
}

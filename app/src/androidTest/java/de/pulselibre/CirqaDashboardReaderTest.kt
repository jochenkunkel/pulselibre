package de.pulselibre

import de.pulselibre.wearable.cirqa.protocol.GarminRealtime

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Uses isolated synthetic SQLite rows; never reads the app's saved health records. */
@RunWith(AndroidJUnit4::class)
class CirqaDashboardReaderTest {
    @Test fun readsReceptionMetadataAndEstimatesModeFromCumulativeStepSnapshots() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-reader-test-").toFile()
        val context = isolatedContext(base, root)
        val now = Instant.parse("2026-11-17T12:00:00Z")
        val fmt = DateTimeFormatter.ISO_INSTANT
        fun steps(secondsAgo: Long, count: Long) = """{"schema":1,"type":"reading","received_at_utc":"${fmt.format(now.minusSeconds(secondsAgo))}","service":7,"steps":$count,"goal":10000}"""
        val pulse = """{"schema":1,"type":"reading","received_at_utc":"${fmt.format(now.minusSeconds(30))}","service":6,"bpm":71}"""
        try {
            CirqaDatabase(context).use { db ->
                listOf(steps(300, 1_000), steps(180, 1_200), steps(60, 1_400), steps(0, 1_505), pulse)
                    .forEach { assertTrue(db.insertLine(it)) }
            }
            val summary = CirqaDashboardReader(context).read(now)
            assertEquals(PulseContext.SPORT, summary.activity.context)
            assertEquals(101.0, summary.activity.cadenceStepsPerMinute!!, 0.001)
            val pulseMetric = summary.metrics.single { it.title == "Herzfrequenz" }
            assertEquals(now.minusSeconds(30), pulseMetric.receivedAt)
            assertEquals("71 bpm", pulseMetric.value)
            val stepsMetric = summary.metrics.single { it.title == "Schritte (Tageszähler)" }
            assertEquals(now, stepsMetric.receivedAt)
            assertEquals("1505", stepsMetric.value)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun stressService13FlowsFromStoredEventToProfileStressBarAndInvalidLatestIsNotStale() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-stress-test-").toFile()
        val context = isolatedContext(base, root)
        val sourceTime = Instant.now()
        val now = sourceTime.plusSeconds(60)
        try {
            val decoded = GarminRealtime.decode(GarminRealtime.STRESS_SERVICE, byteArrayOf(24))
            assertEquals(GarminRealtime.Reading.Stress(24), decoded)
            assertTrue(CirqaLocalLog(context).reading(GarminRealtime.STRESS_SERVICE, decoded!!))
            val summary = CirqaDashboardReader(context).read(now)
            assertEquals(24, summary.stress)
            assertEquals("24 / 100", summary.metrics.single { it.title == "Stress (Geräteskala)" }.value)
            val bar = StressLevelBarView(context, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY, android.graphics.Color.WHITE)
            bar.setStress(summary.stress)
            assertEquals("24", bar.findViewWithTag<android.widget.TextView>("stress_level").text.toString().substringBefore(" "))
            assertTrue(bar.contentDescription.contains("24"))

            CirqaDatabase(context).use { db ->
                val invalidTime = sourceTime.plusSeconds(30).toString()
                assertTrue(db.insertLine("""{"schema":1,"type":"reading","received_at_utc":"$invalidTime","service":13,"stress":101}"""))
            }
            val invalidLatest = CirqaDashboardReader(context).read(now)
            assertNull("invalid latest service-13 data must not leave the old value visible", invalidLatest.stress)
            bar.setStress(invalidLatest.stress)
            assertEquals("–", bar.findViewWithTag<android.widget.TextView>("stress_level").text.toString())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun activeEnergyParsesOnlyTodaysMonotonicService8Counter() {
        val zone = ZoneId.of("UTC")
        val now = Instant.parse("2026-12-03T12:00:00Z")
        fun payload(time: Instant, active: Int) =
            """{"schema":1,"type":"reading","received_at_utc":"$time","service":8,"total":1200,"active":$active}"""
        val first = payload(Instant.parse("2026-12-03T08:00:00Z"), 240)
        val second = payload(Instant.parse("2026-12-03T11:00:00Z"), 510)
        val latest = CirqaDashboardReader.parseLiveActiveEnergy(listOf(first, second), now, zone)
        assertEquals(510.0, latest!!.kcal, 0.001)
        assertEquals("live", latest.source)

        val reset = payload(Instant.parse("2026-12-03T11:30:00Z"), 20) // a mid-day reset makes the counter unusable
        assertNull(CirqaDashboardReader.parseLiveActiveEnergy(listOf(first, second, reset), now, zone))
        val yesterday = payload(Instant.parse("2026-12-02T23:00:00Z"), 9)
        assertNull(CirqaDashboardReader.parseLiveActiveEnergy(listOf(yesterday), now, zone))
    }

    @Test fun sendsBoundedRequestAndParsesSnapshotFromPort() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-contract-test-").toFile()
        val context = prefsIsolatedContext(base, root)
        val zone = ZoneId.systemDefault()
        val now = Instant.parse("2026-12-22T12:00:00Z")
        val nowLocal = now.atZone(zone)
        try {
            context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit().clear()
                .putString("age_years", "30")
                .putString("height_cm", "175")
                .putString("weight_kg", "75")
                .putBoolean(EnergyLevelPreferences.DISPLAY, true)
                .putBoolean(EnergyLevelPreferences.GOAL, true)
                .commit()
            context.getSharedPreferences("activity_detection", Context.MODE_PRIVATE).edit().clear()
                .putInt("window_minutes", 15)
                .commit()
            val pulse = """{"schema":1,"type":"reading","received_at_utc":"${now.minusSeconds(30)}","service":6,"bpm":71}"""
            var captured: DashboardSummaryReadRequest? = null
            val port = DashboardSummaryReadPort { request ->
                captured = request
                DashboardSummarySnapshot(
                    latestPayloads = listOf(pulse),
                    windowPayloads = listOf(pulse),
                    samples = 9,
                    bytes = 1_234L,
                    energy = DashboardEnergySnapshot()
                )
            }

            val summary = CirqaDashboardReader(context, port).read(now, includeTotals = true)

            val request = requireNotNull(captured)
            assertEquals(now, request.now)
            assertEquals(now.plusSeconds(60), request.cutoff)
            assertEquals(
                maxOf(nowLocal.toLocalDate().atStartOfDay(zone).toInstant(), now.minusSeconds(15 * 60L)),
                request.windowStart
            )
            assertTrue(request.includeTotals)
            assertEquals(
                DashboardEnergyReadRequest(
                    rangeStartMs = nowLocal.toLocalDate().minusDays(EnergyLevelForecast.CALIBRATION_WINDOW_DAYS.toLong())
                        .atStartOfDay(zone).toInstant().toEpochMilli(),
                    todayStart = nowLocal.toLocalDate().atStartOfDay(zone).toInstant(),
                    now = now
                ),
                request.energy
            )
            assertEquals(9, summary.samples)
            assertEquals(1_234L, summary.bytes)
            val pulseMetric = summary.metrics.single { it.title == "Herzfrequenz" }
            assertEquals(now.minusSeconds(30), pulseMetric.receivedAt)
            assertEquals("71 bpm", pulseMetric.value)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun disabledEnergySkipsEnergyReadsAndRequestsNoTotals() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dashboard-contract-disabled-").toFile()
        val context = prefsIsolatedContext(base, root)
        val now = Instant.parse("2026-12-22T12:00:00Z")
        try {
            context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit().clear()
                .putBoolean(EnergyLevelPreferences.DISPLAY, false)
                .commit()
            var captured: DashboardSummaryReadRequest? = null
            val port = DashboardSummaryReadPort { request ->
                captured = request
                DashboardSummarySnapshot(emptyList(), emptyList(), samples = 4, bytes = 8L)
            }

            val summary = CirqaDashboardReader(context, port).read(now, includeTotals = false)

            val request = requireNotNull(captured)
            assertFalse(request.includeTotals)
            assertNull(request.energy)
            assertEquals("display_disabled", summary.energyForecast!!.reason)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun prefsIsolatedContext(base: Context, root: File) = object : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
            super.getSharedPreferences("dashboard_contract_$name", mode)
    }

    private fun isolatedContext(base: Context, root: File) = object : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int,
            factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase = openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int,
            factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}

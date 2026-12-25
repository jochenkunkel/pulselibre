package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.wearable.cirqa.protocol.CirqaCanonicalMapping
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Welle 16D Q4: explicit active-calorie source contract, actual export-reader parity and resting-pulse semantics. */
@RunWith(AndroidJUnit4::class)
class Wave16dMappingReaderContractInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "w16d-contract-${root.name}-$name"
            prefNames += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16d-contract-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private fun record(
        device: String,
        metric: String,
        at: Long,
        value: Double,
        unit: String,
        sample: String,
        receivedAt: Long = at + 100L,
    ) = CanonicalObservationRecord(
        deviceId = device,
        metric = metric,
        measuredAtEpochMillis = at,
        value = value,
        unit = unit,
        sampleId = sample,
        receivedAtEpochMillis = receivedAt,
        provenance = GenericObservationProvenance(
            protocol = "garmin-realtime",
            sourceKind = GenericObservationSourceKind.LIVE,
            qualityCode = null,
            timeBasis = "TEST_RECEPTION_ALIGNED",
            schemaVersion = 1,
        ),
    )

    private fun r1Json(at: Long, service: Int, fields: Map<String, Number>): JSONObject =
        JSONObject()
            .put("schema", 1)
            .put("type", "reading")
            .put("received_at_utc", Instant.ofEpochMilli(at).toString())
            .put("service", service)
            .also { json -> fields.forEach { (key, value) -> json.put(key, value) } }

    private fun unquote(field: String): String =
        if (field.length >= 2 && field.startsWith("\"") && field.endsWith("\"")) {
            field.substring(1, field.length - 1).replace("\"\"", "\"")
        } else field

    private fun csvRows(csv: String): List<Map<String, String>> {
        val lines = csv.trim().lines()
        assertTrue(lines.isNotEmpty())
        val header = lines.first().split(',').map { it.trim('\uFEFF') }
        assertEquals("device_id,metric,measured_at_utc,measured_at_epoch_ms,value,unit,sample_id,received_at_utc",
            lines.first().trim('\uFEFF'))
        return lines.drop(1).filter { it.isNotBlank() }.map { line ->
            val cols = line.split(',')
            header.indices.associate { header[it] to unquote(cols[it]) }
        }
    }

    private fun exportActual(context: Context, window: ExportWindow): String =
        ByteArrayOutputStream().also { out ->
            DatabaseUnifiedExportReadPort(context).write(out, window)
        }.toString(Charsets.UTF_8)

    @Test fun liveAndFitActiveCaloriesStaySeparateInDashboardTrendAndActualExport() {
        val previous = TimeZone.getDefault()
        val context = isolated("calories")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val now = LocalDate.of(2026, 12, 25).atTime(12, 0).atZone(zone).toInstant()
            val device = "w16d-cal-device"
            val store = DatabaseCanonicalObservationStore(context)
            assertTrue(store.appendAtomic(listOf(
                record(device, ActiveCaloriesSourceContract.LIVE_METRIC_KEY, now.minusSeconds(60).toEpochMilli(),
                    100.0, "kcal", "live-cal"),
                record(device, ActiveCaloriesSourceContract.FIT_METRIC_KEY, now.minusSeconds(120).toEpochMilli(),
                    50.0, "kcal", "fit-cal"),
            )).committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, device))

            val dashboard = CirqaDashboardReader(context).read(now).metrics.associate { it.title to it.value }
            val activeLabel = dashboard.getValue("Kalorien aktiv (Gerätewert)")
            assertTrue("dashboard must read active_calories=50 without merging LIVE 100 (was=$activeLabel)",
                activeLabel.startsWith("50"))
            assertFalse("LIVE calories_active_live must not be aliased as active_calories",
                activeLabel.contains("100") || activeLabel.contains("150"))

            val trend = DatabaseTrendCardReadPort(context).read(TrendCardReadRequest(
                historyStart = now.minusSeconds(3L * 86_400L),
                completeDaysEnd = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant(),
                stepsWithTodayEnd = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant(),
                bandWeekStartMs = now.minusSeconds(3L * 86_400L).toEpochMilli(),
                bandWeekEndMs = now.plusSeconds(2).toEpochMilli(),
            ))
            assertEquals("trend must use FIT key only", listOf(50.0), trend.activeCalories.map { it.value })
            assertTrue(trend.dataOriginNote!!.contains(device))

            val csv = exportActual(context, ExportWindow(now.minusSeconds(3_600).toEpochMilli(),
                now.plusSeconds(5).toEpochMilli()))
            val rows = csvRows(csv)
            val liveRows = rows.filter { it["metric"] == ActiveCaloriesSourceContract.LIVE_METRIC_KEY }
            val fitRows = rows.filter { it["metric"] == ActiveCaloriesSourceContract.FIT_METRIC_KEY }
            assertEquals("LIVE key exists as its own export row", 1, liveRows.size)
            assertEquals("FIT key exists as its own export row", 1, fitRows.size)
            assertEquals("no merged extra row", 2, rows.size)
            assertEquals(100.0, liveRows.single()["value"]!!.toDouble(), 0.0)
            assertEquals(50.0, fitRows.single()["value"]!!.toDouble(), 0.0)
            assertEquals("kcal", liveRows.single()["unit"])
            assertEquals("kcal", fitRows.single()["unit"])
            assertEquals(device, liveRows.single()["device_id"])
            assertEquals(device, fitRows.single()["device_id"])
            assertEquals("live-cal", liveRows.single()["sample_id"])
            assertEquals("fit-cal", fitRows.single()["sample_id"])
            assertTrue(rows.none { it["value"]!!.toDouble() == 150.0 })
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }

    @Test fun actualExportReaderParityUsesProductionPathAndIdentifiesDifferences() {
        val previous = TimeZone.getDefault()
        val contextA = isolated("export-legacy")
        val contextB = isolated("export-canonical")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val now = LocalDate.of(2026, 12, 25).atTime(12, 0).atZone(zone).toInstant()
            val t1 = now.minusSeconds(600).toEpochMilli()
            val t2 = now.minusSeconds(300).toEpochMilli()
            val events = listOf(
                Triple(t1, GarminRealtime.HEART_RATE_SERVICE, GarminRealtime.Reading.HeartRate(72, 54)),
                Triple(t2, GarminRealtime.STEPS_SERVICE, GarminRealtime.Reading.Steps(1234, 8000)),
                Triple(t2 + 1_000L, GarminRealtime.CALORIES_SERVICE, GarminRealtime.Reading.Calories(900, 100)),
                Triple(t2 + 2_000L, GarminRealtime.SPO2_SERVICE, GarminRealtime.Reading.SpO2(97)),
            )
            CirqaDatabase(contextA).use { db ->
                for ((at, service, reading) in events) {
                    val fields = when (reading) {
                        is GarminRealtime.Reading.HeartRate -> mapOf("bpm" to reading.bpm, "resting_bpm" to (reading.restingBpm ?: 0))
                        is GarminRealtime.Reading.Steps -> mapOf("steps" to reading.count, "goal" to reading.goal)
                        is GarminRealtime.Reading.Calories -> mapOf("total" to reading.total, "active" to reading.active)
                        is GarminRealtime.Reading.SpO2 -> mapOf("spo2_percent" to reading.percent)
                        else -> emptyMap()
                    }
                    assertTrue(db.insertLine(r1Json(at, service, fields).toString()))
                }
            }
            val store = DatabaseCanonicalObservationStore(contextB)
            for ((at, service, reading) in events) {
                val mapped = CirqaCanonicalMapping.map(service, reading, at)
                for ((index, proposal) in mapped.proposals.withIndex()) {
                    val report = store.appendAtomic(listOf(CanonicalObservationRecord(
                        deviceId = "w16d-export-device",
                        metric = proposal.metricId,
                        measuredAtEpochMillis = at,
                        value = proposal.value,
                        unit = proposal.unit,
                        sampleId = "export-$service-$index-${proposal.metricId}",
                        receivedAtEpochMillis = at,
                        provenance = GenericObservationProvenance(
                            protocol = proposal.provenance.protocolId,
                            sourceKind = proposal.provenance.sourceKind,
                            qualityCode = null,
                            timeBasis = "TEST_RECEPTION_ALIGNED",
                            schemaVersion = 1,
                        ),
                    )))
                    assertTrue(report.committed)
                }
            }
            val window = ExportWindow(now.minusSeconds(3_600).toEpochMilli(), now.plusSeconds(5).toEpochMilli())
            val legacyRows = csvRows(exportActual(contextA, window))
            val canonicalRows = csvRows(exportActual(contextB, window))
            assertEquals("legacy export has all paired fields from actual reader", 7, legacyRows.size)
            assertEquals("canonical export has all mapped proposals from actual reader", 7, canonicalRows.size)
            val mapping = mapOf(
                "bpm" to "heart_rate", "resting_bpm" to "resting_heart_rate",
                "steps" to "steps", "goal" to "step_goal",
                "total" to "calories_total", "active" to "calories_active_live",
                "spo2_percent" to "spo2",
            )
            fun normalized(rows: List<Map<String, String>>) = rows.map {
                Triple(it["measured_at_epoch_ms"]!!.toLong(), mapping[it["metric"]] ?: it["metric"], it["value"]!!.toDouble())
            }.sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
            assertEquals("actual export rows must match after documented metric-name projection",
                normalized(legacyRows), normalized(canonicalRows))
            val spo2Legacy = legacyRows.single { it["metric"] == "spo2_percent" }
            val spo2Canonical = canonicalRows.single { it["metric"] == "spo2" }
            assertEquals("%", spo2Legacy["unit"])
            assertEquals("percent", spo2Canonical["unit"])
            assertTrue("legacy device id preserved", legacyRows.all { it["device_id"] == "CIRQA" })
            assertTrue("canonical device id preserved", canonicalRows.all { it["device_id"] == "w16d-export-device" })
            assertEquals("export sorts by epoch", legacyRows.map { it["measured_at_epoch_ms"]!!.toLong() }.sorted(),
                legacyRows.map { it["measured_at_epoch_ms"]!!.toLong() })
        } finally {
            MeasurementDeviceSelectionStore.clear(contextB)
            TimeZone.setDefault(previous)
            contextA.cleanup()
            contextB.cleanup()
        }
    }

    @Test fun restingPulseMissingStaysMissingAndRepeatedDayValueIsLatestNotZero() {
        val previous = TimeZone.getDefault()
        val context = isolated("resting")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val now = LocalDate.of(2026, 12, 25).atTime(12, 0).atZone(zone).toInstant()
            val store = DatabaseCanonicalObservationStore(context)
            val device = "w16d-resting-device"
            assertTrue(store.appendAtomic(listOf(
                record(device, "heart_rate", now.minusSeconds(3_600).toEpochMilli(), 72.0, "bpm", "hr-no-rest"),
                record(device, "resting_heart_rate", now.minusSeconds(5_400).toEpochMilli(), 56.0, "bpm", "rest-1"),
                record(device, "resting_heart_rate", now.minusSeconds(1_800).toEpochMilli(), 54.0, "bpm", "rest-2"),
            )).committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, device))
            val values = CirqaDashboardReader(context).read(now).metrics.associate { it.title to it.value }
            assertTrue("latest repeated daily resting value: ${values["Ruhepuls"]}", values["Ruhepuls"]!!.startsWith("54"))
            assertFalse(values["Ruhepuls"]!!.contains("0 bpm"))

            // A device without any resting_heart_rate row must expose no data, never 0 bpm.
            val other = "w16d-resting-empty"
            assertTrue(store.appendAtomic(listOf(
                record(other, "heart_rate", now.minusSeconds(60).toEpochMilli(), 70.0, "bpm", "hr-only"),
            )).committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, other))
            val empty = CirqaDashboardReader(context).read(now).metrics.associate { it.title to it.value }
            assertEquals("Keine Messdaten", empty["Ruhepuls"])
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }
}

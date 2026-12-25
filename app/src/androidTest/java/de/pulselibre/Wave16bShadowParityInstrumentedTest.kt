package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.activities.DatabaseSportRecognitionSignalsReadPort
import de.pulselibre.activities.HistoricalObservationSportSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportSignalDeviceSelection
import de.pulselibre.wearable.cirqa.protocol.CirqaCanonicalMapping
import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 16B Quest 4: write-free shadow parity between existing R1 event projection (A) and canonical mapping
 * projection (B) on reproducible synthetic fixtures in separate isolated databases. B uses test-only reception-
 * aligned measured timestamps/sample IDs solely for projection comparison; this is NOT the productive time/ID decision
 * and nothing is double-written. No hardware, production data, energy or release evidence.
 */
@RunWith(AndroidJUnit4::class)
class Wave16bShadowParityInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val disk = "w16b-shadow-${root.name}-$name"
            prefNames += disk
            return base.getSharedPreferences(disk, mode)
        }
        fun cleanup() {
            prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private data class FixtureEvent(val at: Long, val service: Int, val reading: GarminRealtime.Reading)

    private fun fixture(now: Instant, zone: ZoneId): List<FixtureEvent> {
        val nowMs = now.toEpochMilli()
        val today = now.atZone(zone).toLocalDate()
        val events = ArrayList<FixtureEvent>()
        // Current local day (now is local noon; all offsets stay inside the day).
        events += FixtureEvent(nowMs - 7_200_000L, GarminRealtime.HEART_RATE_SERVICE, GarminRealtime.Reading.HeartRate(66, null))
        events += FixtureEvent(nowMs - 5_400_000L, GarminRealtime.HEART_RATE_SERVICE, GarminRealtime.Reading.HeartRate(70, 56))
        events += FixtureEvent(nowMs - 60_000L, GarminRealtime.HEART_RATE_SERVICE, GarminRealtime.Reading.HeartRate(72, null))
        events += FixtureEvent(nowMs - 5_000_000L, GarminRealtime.STEPS_SERVICE, GarminRealtime.Reading.Steps(1000, 8000))
        events += FixtureEvent(nowMs - 3_000_000L, GarminRealtime.STEPS_SERVICE, GarminRealtime.Reading.Steps(1200, 8000))
        events += FixtureEvent(nowMs - 30_000L, GarminRealtime.STEPS_SERVICE, GarminRealtime.Reading.Steps(1234, 8000))
        events += FixtureEvent(nowMs - 4_500_000L, GarminRealtime.CALORIES_SERVICE, GarminRealtime.Reading.Calories(900, 100))
        events += FixtureEvent(nowMs - 4_400_000L, GarminRealtime.INTENSITY_SERVICE, GarminRealtime.Reading.Intensity(12, 4))
        events += FixtureEvent(nowMs - 4_300_000L, GarminRealtime.HRV_SERVICE, GarminRealtime.Reading.Hrv(850))
        events += FixtureEvent(nowMs - 4_200_000L, GarminRealtime.STRESS_SERVICE, GarminRealtime.Reading.Stress(24))
        events += FixtureEvent(nowMs - 4_100_000L, GarminRealtime.SPO2_SERVICE, GarminRealtime.Reading.SpO2(97))
        events += FixtureEvent(nowMs - 4_000_000L, GarminRealtime.BODY_BATTERY_SERVICE, GarminRealtime.Reading.BodyBattery(65))
        events += FixtureEvent(nowMs - 3_900_000L, GarminRealtime.RESPIRATION_SERVICE, GarminRealtime.Reading.Respiration(16))
        // Prior local days for trend/daily resting-pulse and step-counter parity.
        for (d in 1L..2L) {
            val day = today.minusDays(d)
            val morning = day.atTime(7, 0).atZone(zone).toInstant().toEpochMilli()
            val noon = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            events += FixtureEvent(morning, GarminRealtime.HEART_RATE_SERVICE, GarminRealtime.Reading.HeartRate(64 + d.toInt(), 53 + d.toInt()))
            events += FixtureEvent(noon, GarminRealtime.STEPS_SERVICE, GarminRealtime.Reading.Steps(4000 + d * 100, 8000))
        }
        return events.sortedBy { it.at }
    }

    private fun r1EventJson(event: FixtureEvent): JSONObject {
        val json = JSONObject()
            .put("schema", 1)
            .put("type", "reading")
            .put("received_at_utc", Instant.ofEpochMilli(event.at).toString())
            .put("service", event.service)
        when (val r = event.reading) {
            is GarminRealtime.Reading.HeartRate -> {
                json.put("bpm", r.bpm)
                if (r.restingBpm != null) json.put("resting_bpm", r.restingBpm)
            }
            is GarminRealtime.Reading.Steps -> json.put("steps", r.count).put("goal", r.goal)
            is GarminRealtime.Reading.Calories -> json.put("total", r.total).put("active", r.active)
            is GarminRealtime.Reading.Intensity -> json.put("moderate", r.moderate).put("vigorous", r.vigorous)
            is GarminRealtime.Reading.Hrv -> json.put("rr_ms", r.rrMs)
            is GarminRealtime.Reading.Stress -> json.put("stress", r.level)
            is GarminRealtime.Reading.SpO2 -> json.put("spo2_percent", r.percent)
            is GarminRealtime.Reading.BodyBattery -> json.put("body_battery", r.level)
            is GarminRealtime.Reading.Respiration -> json.put("breaths_per_min", r.breathsPerMinute)
        }
        return json
    }

    private fun canonicalKey(metric: DashboardMeasurement): String = when (metric) {
        DashboardMeasurement.PULSE -> "heart_rate"
        DashboardMeasurement.RESTING_PULSE -> "resting_heart_rate"
        DashboardMeasurement.STEPS -> "steps"
        DashboardMeasurement.GOAL -> "step_goal"
        DashboardMeasurement.OXYGEN -> "spo2"
        DashboardMeasurement.RR -> "rr_ms"
        DashboardMeasurement.STRESS -> "stress"
        DashboardMeasurement.BODY_BATTERY -> "body_battery"
        DashboardMeasurement.RESPIRATION -> "respiration"
        DashboardMeasurement.CALORIES_TOTAL -> "calories_total"
        DashboardMeasurement.CALORIES_ACTIVE -> "active_calories" // current Dashboard reader lookup, intentionally differs
        DashboardMeasurement.MODERATE -> "moderate_activity_minutes"
        DashboardMeasurement.VIGOROUS -> "vigorous_activity_minutes"
    }

    private fun dashboardValues(summary: CirqaDashboardReader.Summary): Map<String, String> =
        summary.metrics.associate { it.title to it.value }

    @After fun clearHooks() {
        DatabaseCanonicalObservationStore.beforeCommitForTest = null
        DatabaseCanonicalObservationStore.endTransactionForTest = null
    }

    @Test fun syntheticShadowParityReportsDashboardHistoryTrendSportDailyExportSleepAndConcreteDiffs() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val rootA = Files.createTempDirectory(base.cacheDir.toPath(), "w16b-shadow-a-").toFile()
        val rootB = Files.createTempDirectory(base.cacheDir.toPath(), "w16b-shadow-b-").toFile()
        val contextA = IsolatedContext(base, rootA)
        val contextB = IsolatedContext(base, rootB)
        val zone = ZoneId.systemDefault()
        val now = LocalDate.of(2026, 12, 25).atTime(12, 0).atZone(zone).toInstant()
        val deviceId = "shadow-cirqa-canonical"
        val events = fixture(now, zone)
        val legacySource = ArrayList<Pair<Int, JSONObject>>()
        val canonicalProposals = ArrayList<Pair<FixtureEvent, de.pulselibre.wearable.cirqa.protocol.CirqaCanonicalProposal>>()
        try {
            // A: existing R1 event path only.
            CirqaDatabase(contextA).use { db ->
                events.forEachIndexed { index, event ->
                    val json = r1EventJson(event)
                    assertTrue("R1 event must insert", db.insertLine(json.toString()))
                    legacySource += (index + 1) to json
                }
                // Production refreshes the derived LIVE projection before readers (sport port does not refresh itself).
                assertTrue(UnifiedMeasurements(db.writableDatabase).refreshForRead())
            }
            // B: pure mapping proposals written to a separate isolated synthetic canonical DB.
            val store = DatabaseCanonicalObservationStore(contextB)
            events.forEachIndexed { index, event ->
                val mapped = CirqaCanonicalMapping.map(event.service, event.reading, event.at)
                assertTrue("only absent optional resting pulse may be omitted: ${mapped.omissions}",
                    mapped.omissions.all { it.sourceField == "resting_bpm" && it.reason == "ABSENT_VALUE_NOT_ZERO" })
                for (p in mapped.proposals) {
                    canonicalProposals += event to p
                    val record = CanonicalObservationRecord(
                        deviceId = deviceId,
                        metric = p.metricId,
                        measuredAtEpochMillis = event.at, // synthetic shadow alignment only, not productive decision
                        value = p.value,
                        unit = p.unit,
                        sampleId = "shadow-$index-${p.metricId}",
                        receivedAtEpochMillis = event.at,
                        provenance = GenericObservationProvenance(
                            protocol = "garmin-realtime",
                            sourceKind = GenericObservationSourceKind.LIVE,
                            qualityCode = null,
                            timeBasis = "SHADOW_TEST_RECEPTION_ALIGNED",
                            schemaVersion = 1,
                        ),
                    )
                    val report = store.appendAtomic(listOf(record))
                    assertTrue("shadow canonical insert ${p.metricId}: $report", report.committed)
                    assertEquals(1, report.persistedCount)
                }
            }
            assertTrue(MeasurementDeviceSelectionStore.select(contextB, deviceId))
            assertEquals(27, canonicalProposals.size)

            // 1) Dashboard values: all compatible metrics match; missing-resting-latest and active-calorie key differ.
            val dashA = CirqaDashboardReader(contextA).read(now)
            val dashB = CirqaDashboardReader(contextB).read(now)
            val valuesA = dashboardValues(dashA)
            val valuesB = dashboardValues(dashB)
            val dashDiffs = valuesA.keys.filter { valuesA[it] != valuesB[it] }.sorted()
            assertEquals("Dashboard parity except documented RESTING_PULSE/CALORIES_ACTIVE gaps",
                listOf("Kalorien aktiv (Gerätewert)", "Ruhepuls"), dashDiffs)
            assertEquals("Keine Messdaten", valuesA["Ruhepuls"])
            assertEquals("56 bpm", valuesB["Ruhepuls"])
            assertEquals("100", valuesA["Kalorien aktiv (Gerätewert)"])
            assertEquals("Keine Messdaten", valuesB["Kalorien aktiv (Gerätewert)"])
            assertEquals(valuesA["Herzfrequenz"], valuesB["Herzfrequenz"])
            assertEquals("72 bpm", valuesB["Herzfrequenz"])
            assertEquals(valuesA["Schritte (Tageszähler)"], valuesB["Schritte (Tageszähler)"])
            assertEquals("1234", valuesB["Schritte (Tageszähler)"])
            assertEquals(valuesA["Stress (Geräteskala)"], valuesB["Stress (Geräteskala)"])
            assertEquals("24 / 100", valuesB["Stress (Geräteskala)"])
            assertEquals(valuesA["Sauerstoffsättigung · SpO₂"], valuesB["Sauerstoffsättigung · SpO₂"])
            assertEquals("97 %", valuesB["Sauerstoffsättigung · SpO₂"])
            assertEquals(valuesA["RR-Intervall (kein RMSSD)"], valuesB["RR-Intervall (kein RMSSD)"])
            assertEquals("850 ms", valuesB["RR-Intervall (kein RMSSD)"])
            assertEquals(dashA.stress, dashB.stress)
            assertEquals(dashA.bodyBattery, dashB.bodyBattery)

            // 2) Daily value contract: values/times match except active calories key mismatch.
            val dailyStart = now.minusSeconds(3L * 86_400L)
            val dailyEnd = now.plusSeconds(2)
            val dailyDiffs = ArrayList<String>()
            CirqaDatabase(contextB).use { helperB ->
                helperB.ensureHistoricalStoreCopied()
                val dbB = helperB.readableDatabase
                val reader = CanonicalDeviceObservationReader(contextB)
                for (metric in DashboardMeasurement.values()) {
                    val legacy = DatabaseDailyValueReadPort(contextA)
                        .read(metric, dailyStart, dailyEnd)
                        .map { it.first.toEpochMilli() to it.second }
                        .sortedWith(compareBy({ it.first }, { it.second }))
                    val canonical = reader.readRange(dbB, deviceId, canonicalKey(metric),
                        dailyStart.toEpochMilli(), dailyEnd.toEpochMilli())
                        .map { it.measuredAtMs to it.normalizedValue }
                        .sortedWith(compareBy({ it.first }, { it.second }))
                    if (legacy != canonical) dailyDiffs += metric.name
                    if (metric != DashboardMeasurement.CALORIES_ACTIVE) {
                        assertEquals("daily parity ${metric.name}: legacy=$legacy canonical=$canonical", legacy, canonical)
                    }
                }
            }
            assertEquals(listOf("CALORIES_ACTIVE"), dailyDiffs)

            // 3) History: compatible live metrics match buckets exactly; no sleep is invented.
            val historySections = setOf("heart_rate", "spo2", "stress", "respiration", "resting_heart_rate", "body_battery")
            val historyA = CirqaHistoryReader(contextA).read(HistoryRange.DAY, now, sections = historySections)
            val historyB = CirqaHistoryReader(contextB).read(HistoryRange.DAY, now, sections = historySections)
            for (key in historySections) {
                val seriesA = historyA.chartSeries?.get(key)
                val seriesB = historyB.chartSeries?.get(key)
                assertNotNull("legacy history series $key missing", seriesA)
                assertNotNull("canonical history series $key missing", seriesB)
                assertEquals("history $key count", seriesA!!.count, seriesB!!.count)
                assertEquals("history $key buckets values", seriesA.buckets.map {
                    listOf(it.start, it.end, it.minimum, it.median, it.maximum, it.count, it.mean)
                }, seriesB.buckets.map {
                    listOf(it.start, it.end, it.minimum, it.median, it.maximum, it.count, it.mean)
                })
            }
            val sleepA = DatabaseSleepStageReadPort(contextA).read(
                SleepStageReadRequest(now.minusSeconds(6 * 3600L).toEpochMilli(), now.plusSeconds(1).toEpochMilli())
            )
            val sleepB = DatabaseSleepStageReadPort(contextB).read(
                SleepStageReadRequest(now.minusSeconds(6 * 3600L).toEpochMilli(), now.plusSeconds(1).toEpochMilli())
            )
            assertTrue(sleepA.isEmpty() && sleepB.isEmpty())

            // 4) Trend: resting/steps match; live stress/moderate/vigorous are not yet projected in legacy trend path.
            val todayStart = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()
            val tomorrowStart = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
            val trendRequest = TrendCardReadRequest(
                historyStart = now.atZone(zone).toLocalDate().minusDays(8).atStartOfDay(zone).toInstant(),
                completeDaysEnd = todayStart,
                stepsWithTodayEnd = tomorrowStart,
                bandWeekStartMs = now.minusSeconds(7L * 86_400L).toEpochMilli(),
                bandWeekEndMs = now.plusSeconds(1).toEpochMilli(),
            )
            val trendA = DatabaseTrendCardReadPort(contextA).read(trendRequest)
            val trendB = DatabaseTrendCardReadPort(contextB).read(trendRequest)
            fun ordered(rows: List<Pair<Instant, Double>>) =
                rows.sortedWith(compareBy({ it.first }, { it.second }))
            assertEquals(ordered(trendA.restingPulseRows), ordered(trendB.restingPulseRows))
            assertEquals(2, trendB.restingPulseRows.size)
            assertEquals(ordered(trendA.stepsRows), ordered(trendB.stepsRows))
            assertEquals(2, trendB.stepsRows.size)
            assertEquals(ordered(trendA.stepsWithTodayRows), ordered(trendB.stepsWithTodayRows))
            assertEquals(5, trendB.stepsWithTodayRows.size)
            assertTrue("legacy trend stress reads BAND only", trendA.stressRows.isEmpty())
            assertTrue("canonical selected device sees live stress", trendB.stressRows.isNotEmpty())
            assertTrue(trendA.moderateMinutes.isEmpty() && trendA.vigorousMinutes.isEmpty())
            assertTrue(trendB.moderateMinutes.isNotEmpty() && trendB.vigorousMinutes.isNotEmpty())
            assertTrue("active_calories key gap: both trend paths empty", trendA.activeCalories.isEmpty() && trendB.activeCalories.isEmpty())

            // 5) Sport: heart-rate/steps projection values and timestamps match; no speed is invented.
            val sportRequest = SportRecognitionSignalsRequest(now.minusSeconds(3 * 3600L).toEpochMilli(), now.plusSeconds(1).toEpochMilli())
            val sportA = DatabaseSportRecognitionSignalsReadPort(contextA).read(sportRequest)
            val sportB = HistoricalObservationSportSignalsReadPort(
                HistoricalObservationRepository(contextB),
                SportSignalDeviceSelection.Single(deviceId),
            ).read(sportRequest)
            fun points(list: List<de.pulselibre.ProjectionPoint>) = list.map { it.measuredAtMs to it.value }
            assertEquals(points(sportA.heartRate), points(sportB.heartRate))
            assertEquals(points(sportA.steps), points(sportB.steps))
            assertEquals(3, sportB.heartRate.size)
            assertEquals(3, sportB.steps.size)
            assertTrue(sportA.speed.isEmpty() && sportB.speed.isEmpty())

            // 6) Export projection: same 27 records/values/times under legacy raw-field names; CSV metric labels and
            // spo2 unit alias differ until Wave 17 defines a canonical export projection (documented difference).
            val legacyRecords = legacySource.flatMap { (eventId, json) ->
                val timeMs = Instant.parse(json.getString("received_at_utc")).toEpochMilli()
                LiveReadingFields.rows(eventId.toLong(), json, timeMs)
                    .map { RawExportRecord("CIRQA", it.metric, it.timeMs, it.value, it.unit, it.sampleId, null) }
            }
            val canonicalRecords = canonicalProposals.map { (event, p) ->
                RawExportRecord(deviceId, p.metricId, event.at, p.value, p.unit, "shadow-${p.metricId}", event.at)
            }
            assertEquals(legacyRecords.size, canonicalRecords.size)
            assertEquals(canonicalRecords.size, exportRows(canonicalRecords, ExportWindow(now.minusSeconds(3L * 86_400L).toEpochMilli(), now.plusSeconds(2).toEpochMilli())).count())
            val exportCsv = exportRawCsv(canonicalRecords, ExportWindow(now.minusSeconds(3L * 86_400L).toEpochMilli(), now.plusSeconds(2).toEpochMilli()))
            assertTrue(exportCsv.contains("device_id,metric,measured_at_utc,measured_at_epoch_ms,value,unit,sample_id,received_at_utc"))
            val metricNameMap = mapOf(
                "bpm" to "heart_rate", "resting_bpm" to "resting_heart_rate", "goal" to "step_goal",
                "total" to "calories_total", "active" to "calories_active_live",
                "moderate" to "moderate_activity_minutes", "vigorous" to "vigorous_activity_minutes",
                "spo2_percent" to "spo2", "breaths_per_min" to "respiration",
            )
            val legacyNormalized = legacyRecords.map { Triple(it.measuredAtEpochMillis, metricNameMap[it.metric] ?: it.metric, it.value) }.sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
            val canonicalNormalized = canonicalRecords.map { Triple(it.measuredAtEpochMillis, it.metric, it.value) }.sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
            assertEquals(legacyNormalized, canonicalNormalized)
            val spo2LegacyUnit = legacyRecords.single { it.metric == "spo2_percent" }.unit
            val spo2CanonicalUnit = canonicalRecords.single { it.metric == "spo2" }.unit
            assertEquals("%", spo2LegacyUnit)
            assertEquals("percent", spo2CanonicalUnit)
            println("W16B_SHADOW_PARITY events=${events.size} canonicalRows=${canonicalRecords.size} " +
                "dashboardDiffs=$dashDiffs dailyDiffs=$dailyDiffs trendStressCanonical=${trendB.stressRows.size} " +
                "trendModerateCanonical=${trendB.moderateMinutes.size} exportMetricLabelDifference=true " +
                "scope=synthetic_shadow_no_double_write_no_hardware")
        } finally {
            MeasurementDeviceSelectionStore.clear(contextB)
            contextA.cleanup()
            contextB.cleanup()
        }
    }
}

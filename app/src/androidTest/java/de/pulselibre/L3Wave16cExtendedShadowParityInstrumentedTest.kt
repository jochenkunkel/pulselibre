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
import java.util.TimeZone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Independent Welle-16C L3 shadow parity extension on top of Wave16bShadowParityInstrumentedTest:
 * day rollover, DST/fall-back, timezone switch, counter reset, out-of-order events, same-ms identical events,
 * missing optionals, unknown quality, multiple devices and FIT/LIVE overlap. Synthetic isolated DBs only.
 */
@RunWith(AndroidJUnit4::class)
class L3Wave16cExtendedShadowParityInstrumentedTest {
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
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val disk = "l3w16c-shadow-${root.name}-$name"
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
        DashboardMeasurement.CALORIES_ACTIVE -> "active_calories"
        DashboardMeasurement.MODERATE -> "moderate_activity_minutes"
        DashboardMeasurement.VIGOROUS -> "vigorous_activity_minutes"
    }

    private fun dashboardValues(summary: CirqaDashboardReader.Summary): Map<String, String> =
        summary.metrics.associate { it.title to it.value }

    private fun seedCanonical(
        context: Context,
        deviceId: String,
        events: List<FixtureEvent>,
        startRow: Int = 0,
    ): Int {
        val store = DatabaseCanonicalObservationStore(context)
        var count = 0
        events.forEachIndexed { index, event ->
            val mapped = CirqaCanonicalMapping.map(event.service, event.reading, event.at)
            for (p in mapped.proposals) {
                val record = CanonicalObservationRecord(
                    deviceId = deviceId,
                    metric = p.metricId,
                    measuredAtEpochMillis = event.at,
                    value = p.value,
                    unit = p.unit,
                    sampleId = "l3shadow-${startRow + index}-${p.metricId}",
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
                assertTrue("canonical insert ${p.metricId}: $report", report.committed)
                count += report.persistedCount
            }
        }
        return count
    }

    private fun runShadowScenario(
        name: String,
        zone: ZoneId,
        now: Instant,
        events: List<FixtureEvent>,
    ): String {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val rootA = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-sh-a-").toFile()
        val rootB = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-sh-b-").toFile()
        val contextA = IsolatedContext(base, rootA)
        val contextB = IsolatedContext(base, rootB)
        val deviceId = "l3shadow-device-${System.nanoTime()}"
        try {
            var r1Inserted = 0
            CirqaDatabase(contextA).use { db ->
                events.forEach { event ->
                    if (db.insertLine(r1EventJson(event).toString())) r1Inserted++
                }
                assertTrue(UnifiedMeasurements(db.writableDatabase).refreshForRead())
            }
            val canonicalRows = seedCanonical(contextB, deviceId, events)
            assertTrue(MeasurementDeviceSelectionStore.select(contextB, deviceId))

            val dashA = dashboardValues(CirqaDashboardReader(contextA).read(now))
            val dashB = dashboardValues(CirqaDashboardReader(contextB).read(now))
            val dashboardDiffs = dashA.keys.filter { dashA[it] != dashB[it] }.sorted()
                .map { "$it(A=${dashA[it]},B=${dashB[it]})" }

            val rangeStart = now.minusSeconds(4L * 86_400L).toEpochMilli()
            val rangeEnd = now.plusSeconds(2L).toEpochMilli()
            val dailyDiffs = ArrayList<String>()
            CirqaDatabase(contextB).use { helperB ->
                helperB.ensureHistoricalStoreCopied()
                val dbB = helperB.readableDatabase
                val reader = CanonicalDeviceObservationReader(contextB)
                for (metric in DashboardMeasurement.values()) {
                    val legacy = DatabaseDailyValueReadPort(contextA)
                        .read(metric, Instant.ofEpochMilli(rangeStart), Instant.ofEpochMilli(rangeEnd))
                        .map { it.first.toEpochMilli() to it.second }
                        .sortedWith(compareBy({ it.first }, { it.second }))
                    val canonical = reader.readRange(dbB, deviceId, canonicalKey(metric), rangeStart, rangeEnd)
                        .map { it.measuredAtMs to it.normalizedValue }
                        .sortedWith(compareBy({ it.first }, { it.second }))
                    if (legacy != canonical) dailyDiffs += "${metric.name}(A=${legacy.size},B=${canonical.size})"
                }
            }

            val historySections = setOf("heart_rate", "spo2", "stress", "respiration", "resting_heart_rate", "body_battery")
            val historyA = CirqaHistoryReader(contextA).read(HistoryRange.DAY, now, sections = historySections)
            val historyB = CirqaHistoryReader(contextB).read(HistoryRange.DAY, now, sections = historySections)
            val historyDiffs = ArrayList<String>()
            for (key in historySections) {
                val seriesA = historyA.chartSeries?.get(key)
                val seriesB = historyB.chartSeries?.get(key)
                val a = seriesA?.buckets?.map { listOf(it.start, it.end, it.minimum, it.median, it.maximum, it.count, it.mean) }
                val b = seriesB?.buckets?.map { listOf(it.start, it.end, it.minimum, it.median, it.maximum, it.count, it.mean) }
                if (a != b) historyDiffs += "$key(A=${seriesA?.count ?: 0},B=${seriesB?.count ?: 0})"
            }

            val todayStart = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()
            val tomorrowStart = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
            val trendRequest = TrendCardReadRequest(
                historyStart = now.atZone(zone).toLocalDate().minusDays(8).atStartOfDay(zone).toInstant(),
                completeDaysEnd = todayStart,
                stepsWithTodayEnd = tomorrowStart,
                bandWeekStartMs = now.minusSeconds(7L * 86_400L).toEpochMilli(),
                bandWeekEndMs = now.plusSeconds(1L).toEpochMilli(),
            )
            val trendA = DatabaseTrendCardReadPort(contextA).read(trendRequest)
            val trendB = DatabaseTrendCardReadPort(contextB).read(trendRequest)
            fun ordered(rows: List<Pair<Instant, Double>>) =
                rows.sortedWith(compareBy({ it.first }, { it.second }))
            val trendDiffs = ArrayList<String>()
            if (ordered(trendA.restingPulseRows) != ordered(trendB.restingPulseRows))
                trendDiffs += "resting(A=${trendA.restingPulseRows.size},B=${trendB.restingPulseRows.size})"
            if (ordered(trendA.stepsRows) != ordered(trendB.stepsRows))
                trendDiffs += "steps(A=${trendA.stepsRows.size},B=${trendB.stepsRows.size})"
            if (ordered(trendA.stepsWithTodayRows) != ordered(trendB.stepsWithTodayRows))
                trendDiffs += "stepsToday(A=${trendA.stepsWithTodayRows.size},B=${trendB.stepsWithTodayRows.size})"
            if (trendA.stressRows != trendB.stressRows)
                trendDiffs += "stress(A=${trendA.stressRows.size},B=${trendB.stressRows.size})"
            if (trendA.moderateMinutes != trendB.moderateMinutes)
                trendDiffs += "moderate(A=${trendA.moderateMinutes.size},B=${trendB.moderateMinutes.size})"
            if (trendA.vigorousMinutes != trendB.vigorousMinutes)
                trendDiffs += "vigorous(A=${trendA.vigorousMinutes.size},B=${trendB.vigorousMinutes.size})"
            if (trendA.activeCalories.size != trendB.activeCalories.size)
                trendDiffs += "activeCal(A=${trendA.activeCalories.size},B=${trendB.activeCalories.size})"

            val sportRequest = SportRecognitionSignalsRequest(
                now.minusSeconds(3L * 3600L).toEpochMilli(), now.plusSeconds(1L).toEpochMilli()
            )
            val sportA = DatabaseSportRecognitionSignalsReadPort(contextA).read(sportRequest)
            val sportB = HistoricalObservationSportSignalsReadPort(
                HistoricalObservationRepository(contextB), SportSignalDeviceSelection.Single(deviceId)
            ).read(sportRequest)
            fun points(list: List<ProjectionPoint>) = list.map { it.measuredAtMs to it.value }
            val sportDiffs = ArrayList<String>()
            if (points(sportA.heartRate) != points(sportB.heartRate))
                sportDiffs += "hr(A=${sportA.heartRate.size},B=${sportB.heartRate.size})"
            if (points(sportA.steps) != points(sportB.steps))
                sportDiffs += "steps(A=${sportA.steps.size},B=${sportB.steps.size})"
            if (points(sportA.speed) != points(sportB.speed))
                sportDiffs += "speed(A=${sportA.speed.size},B=${sportB.speed.size})"

            val sleepA = DatabaseSleepStageReadPort(contextA).read(
                SleepStageReadRequest(now.minusSeconds(6L * 3600L).toEpochMilli(), now.plusSeconds(1L).toEpochMilli())
            )
            val sleepB = DatabaseSleepStageReadPort(contextB).read(
                SleepStageReadRequest(now.minusSeconds(6L * 3600L).toEpochMilli(), now.plusSeconds(1L).toEpochMilli())
            )

            val exportA = ByteArrayOutputStream().also { out ->
                DatabaseUnifiedExportReadPort(contextA).write(out, ExportWindow(rangeStart, rangeEnd))
            }.toString(Charsets.UTF_8)
            val exportB = ByteArrayOutputStream().also { out ->
                DatabaseUnifiedExportReadPort(contextB).write(out, ExportWindow(rangeStart, rangeEnd))
            }.toString(Charsets.UTF_8)
            fun exportMetrics(csv: String) = csv.lines().drop(1).dropLast(1)
                .map { it.split(',').getOrNull(1) ?: "" }.filter { it.isNotBlank() }.toSet().sorted()
            fun exportCount(csv: String) = csv.lines().drop(1).count { it.isNotBlank() }

            val summary = "L3_16C_SHADOW scenario=$name zone=$zone r1Inserted=$r1Inserted " +
                "r1Offered=${events.size} canonicalRows=$canonicalRows " +
                "dashboardDiffs=$dashboardDiffs dailyDiffs=$dailyDiffs historyDiffs=$historyDiffs " +
                "trendDiffs=$trendDiffs sportDiffs=$sportDiffs " +
                "sleepA=${sleepA.size} sleepB=${sleepB.size} " +
                "exportA=${exportCount(exportA)} exportB=${exportCount(exportB)} " +
                "exportAMetrics=${exportMetrics(exportA)} exportBMetrics=${exportMetrics(exportB)}"
            println(summary)
            return summary
        } finally {
            MeasurementDeviceSelectionStore.clear(contextB)
            contextA.cleanup()
            contextB.cleanup()
        }
    }

    @Test fun dayRolloverCounterResetOutOfOrderAndDstScenarios() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val day1 = LocalDate.of(2026, 3, 29) // DST spring-forward day in Berlin (23 h)
            val day2 = LocalDate.of(2026, 3, 30)
            val now = day2.atTime(12, 0).atZone(zone).toInstant()
            val inOrder = listOf(
                FixtureEvent(day1.atTime(0, 30).atZone(zone).toInstant().toEpochMilli(), 6, GarminRealtime.Reading.HeartRate(70, 55)),
                FixtureEvent(day1.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), 7, GarminRealtime.Reading.Steps(8000, 8000)),
                FixtureEvent(day1.atTime(23, 30).atZone(zone).toInstant().toEpochMilli(), 7, GarminRealtime.Reading.Steps(200, 8000)),
                FixtureEvent(day2.atTime(0, 5).atZone(zone).toInstant().toEpochMilli(), 6, GarminRealtime.Reading.HeartRate(66, null)),
                FixtureEvent(day2.atTime(6, 0).atZone(zone).toInstant().toEpochMilli(), 6, GarminRealtime.Reading.HeartRate(68, 54)),
                FixtureEvent(day2.atTime(8, 0).atZone(zone).toInstant().toEpochMilli(), 7, GarminRealtime.Reading.Steps(500, 8000)),
                FixtureEvent(day2.atTime(10, 0).atZone(zone).toInstant().toEpochMilli(), 6, GarminRealtime.Reading.HeartRate(71, null)),
            )
            // Deliberately out-of-order insertion (later events first).
            val outOfOrder = listOf(inOrder[6], inOrder[5], inOrder[2], inOrder[0], inOrder[4], inOrder[1], inOrder[3])
            runShadowScenario("dst_day_rollover_counter_reset_out_of_order", zone, now, outOfOrder)

            // Fall-back day (2026-10-25, 25 h): repeated local hour, same local wall time at two instants.
            val fallDay = LocalDate.of(2026, 10, 25)
            val fallNow = LocalDate.of(2026, 10, 26).atTime(12, 0).atZone(zone).toInstant()
            val fallEvents = listOf(
                FixtureEvent(fallDay.atTime(2, 30).atZone(zone).toInstant().toEpochMilli(), 6, GarminRealtime.Reading.HeartRate(61, 50)),
                FixtureEvent(fallDay.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), 7, GarminRealtime.Reading.Steps(3000, 8000)),
                FixtureEvent(fallDay.atTime(2, 30).atZone(zone).toInstant().toEpochMilli() + 3_600_000L, 6, GarminRealtime.Reading.HeartRate(62, null)),
            )
            runShadowScenario("dst_fall_back_repeated_hour", zone, fallNow, fallEvents)

            // Same instants read with a different default timezone (New York) to test local-day boundaries.
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val nyZone = ZoneId.of("America/New_York")
            runShadowScenario("timezone_switch_new_york", nyZone, fallNow, fallEvents)
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test fun sameMillisecondIdenticalEventsMissingOptionalAndMultipleMetrics() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val now = LocalDate.of(2026, 12, 25).atTime(12, 0).atZone(zone).toInstant()
            val sameMsA = now.minusSeconds(600L).toEpochMilli()
            val sameMsB = now.minusSeconds(600L).toEpochMilli()
            val events = listOf(
                FixtureEvent(sameMsA, 6, GarminRealtime.Reading.HeartRate(72, null)),
                FixtureEvent(sameMsB, 6, GarminRealtime.Reading.HeartRate(72, null)),
                FixtureEvent(now.minusSeconds(500L).toEpochMilli(), 7, GarminRealtime.Reading.Steps(0, 0)),
                FixtureEvent(now.minusSeconds(400L).toEpochMilli(), 8, GarminRealtime.Reading.Calories(100, 0)),
                FixtureEvent(now.minusSeconds(400L).toEpochMilli(), 10, GarminRealtime.Reading.Intensity(1, 0)),
            )
            runShadowScenario("same_ms_identical_missing_optional", zone, now, events)
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test fun multipleCanonicalDevicesStayIsolatedAndUnknownQualityRemainsExplicit() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-multi-").toFile()
        val context = IsolatedContext(base, root)
        try {
            val now = LocalDate.of(2026, 12, 25).atTime(12, 0).atZone(ZoneId.of("Europe/Berlin")).toInstant()
            val store = DatabaseCanonicalObservationStore(context)
            val prov = GenericObservationProvenance(sourceKind = GenericObservationSourceKind.HISTORY, qualityCode = "FUTURE_QUALITY")
            val records = listOf(
                CanonicalObservationRecord("l3w16c-multi-a", "heart_rate", now.minusSeconds(60).toEpochMilli(), 71.0, "bpm", "multi-a", now.toEpochMilli(), prov),
                CanonicalObservationRecord("l3w16c-multi-b", "heart_rate", now.minusSeconds(60).toEpochMilli(), 99.0, "bpm", "multi-b", now.toEpochMilli(), prov),
            )
            assertTrue(store.appendAtomic(records).committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, "l3w16c-multi-a"))
            val a = CirqaDashboardReader(context).read(now).metrics.single { it.title == "Herzfrequenz" }
            println("L3_16C_MULTI selectedA=${a.value} note=${a.note}")
            assertEquals("71 bpm", a.value)
            assertTrue(a.note.contains("FUTURE_QUALITY"))
            assertTrue(MeasurementDeviceSelectionStore.select(context, "l3w16c-multi-b"))
            val b = CirqaDashboardReader(context).read(now).metrics.single { it.title == "Herzfrequenz" }
            println("L3_16C_MULTI selectedB=${b.value} note=${b.note}")
            assertEquals("99 bpm", b.value)
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            context.cleanup()
        }
    }

    @Test fun fitAndLiveOverlapStaySeparatedInCanonicalStoreAndFitTypedRead() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-fitlive-").toFile()
        val context = IsolatedContext(base, root)
        try {
            val sha = "c".repeat(64)
            val baseMs = 1_800_000_000_000L
            CirqaDatabase(context).use { db ->
                db.commitFitFile(
                    sourceSha256 = sha, fileBytes = 100, relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = baseMs + 100,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(FitHistoricalObservations.Observation(
                        metric = FitHistoricalObservations.Metric.HEART_RATE,
                        timestampEpochMillis = baseMs, value = 70.0,
                        unit = FitHistoricalObservations.Metric.HEART_RATE.unit,
                        sourceFileSha256 = sha, recordOrdinal = 1, globalMessageNumber = 20, fieldNumber = 3,
                        quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                        idempotencyKey = "fit-shadow-1", duplicateFingerprint = "fp-fit-shadow-1",
                        timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    )),
                    deviceKey = "fit-shadow-device",
                )
            }
            val prov = GenericObservationProvenance(sourceKind = GenericObservationSourceKind.LIVE, protocol = "garmin-realtime")
            assertTrue(DatabaseCanonicalObservationStore(context).use { it.appendAtomic(listOf(
                CanonicalObservationRecord("fit-shadow-device", "heart_rate", baseMs + 60_000L, 77.0, "bpm", "generic-shadow-1", baseMs + 60_100L, prov)
            )) }.committed)
            val repo = HistoricalObservationRepository(context)
            val page = repo.read(HistoricalObservationQuery(
                Instant.ofEpochMilli(baseMs - 1), Instant.ofEpochMilli(baseMs + 120_000L), metric = "heart_rate", limit = 100
            ))
            println("L3_16C_FIT_LIVE rows=${page.observations.map { it.sampleId to it.source }}")
            assertEquals(2, page.observations.size)
            assertEquals(setOf(HistoricalObservationSource.FIT, HistoricalObservationSource.GENERIC),
                page.observations.map { it.source }.toSet())
            val typed = FitHistoryReader(DatabaseFitHistoryReadPort(context))
                .readTyped(Instant.ofEpochMilli(baseMs - 1), Instant.ofEpochMilli(baseMs + 120_000L))
            println("L3_16C_FIT_LIVE typed=${typed.observations.map { it.sampleId to it.source }}")
            assertEquals(listOf("fit-shadow-1" to HistoricalObservationSource.FIT),
                typed.observations.map { it.sampleId to it.source })
            assertTrue(MeasurementDeviceSelectionStore.select(context, "fit-shadow-device"))
            val latest = CirqaDashboardReader(context).read(Instant.ofEpochMilli(baseMs + 120_000L))
                .metrics.single { it.title == "Herzfrequenz" }
            println("L3_16C_FIT_LIVE selectedDashboard=${latest.value} note=${latest.note}")
            assertEquals("77 bpm", latest.value)
            assertTrue(latest.note.contains("IMPORT"))
        } finally { context.cleanup() }
    }
    // --- Stale step goal from the previous day must not be shown as today's goal -----------------------------
    @Test fun dayRolloverDoesNotShowPreviousDayStepGoal() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val today = LocalDate.of(2026, 10, 26)
            val now = today.atTime(12, 0).atZone(zone).toInstant()
            val yesterdaySteps = FixtureEvent(
                today.minusDays(1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                7, GarminRealtime.Reading.Steps(3000, 8000),
            )
            val rootA = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-goal-a-").toFile()
            val rootB = Files.createTempDirectory(base.cacheDir.toPath(), "l3w16c-goal-b-").toFile()
            val contextA = IsolatedContext(base, rootA)
            val contextB = IsolatedContext(base, rootB)
            val device = "l3w16c-goal-device-${System.nanoTime()}"
            try {
                CirqaDatabase(contextA).use { db ->
                    assertTrue(db.insertLine(r1EventJson(yesterdaySteps).toString()))
                    assertTrue(UnifiedMeasurements(db.writableDatabase).refreshForRead())
                }
                assertTrue(seedCanonical(contextB, device, listOf(yesterdaySteps)) == 2)
                assertTrue(MeasurementDeviceSelectionStore.select(contextB, device))
                val legacy = CirqaDashboardReader(contextA).read(now).metrics.associate { it.title to it.value }
                val canonical = CirqaDashboardReader(contextB).read(now).metrics.associate { it.title to it.value }
                println("L3_16C_STALE_GOAL legacySteps=${legacy["Schritte (Tageszähler)"]} canonicalSteps=${canonical["Schritte (Tageszähler)"]} " +
                    "legacyGoal=${legacy["Schrittziel"]} canonicalGoal=${canonical["Schrittziel"]}")
                assertEquals("previous day step must not appear as today's steps",
                    legacy["Schritte (Tageszähler)"], canonical["Schritte (Tageszähler)"])
                assertEquals("previous day step goal must not appear as today's goal",
                    legacy["Schrittziel"], canonical["Schrittziel"])
            } finally {
                MeasurementDeviceSelectionStore.clear(contextB)
                contextA.cleanup()
                contextB.cleanup()
            }
        } finally {
            TimeZone.setDefault(previous)
        }
    }

}

package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.activities.HistoricalObservationSportSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportSignalDeviceSelection
import de.pulselibre.activities.recognition.SportRecognition
import de.pulselibre.activities.recognition.SportSignalAnalyzer
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableValue
import de.pulselibre.wearable.virtual.VirtualClock
import de.pulselibre.wearable.virtual.VirtualDeviceSpec
import de.pulselibre.wearable.virtual.VirtualObservationSample
import de.pulselibre.wearable.virtual.VirtualWearableAdapter
import de.pulselibre.wearable.virtual.VirtualWearableSession
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Checks virtual Alpha/Beta history through existing productive domain/projection/view models without special
 * virtual-tracker UI code. Uses an isolated temporary SQLite database and no BLE/Android hardware service.
 * The CIRQA JSON dashboard/sleep read paths that still require CIRQA rows are documented in
 * `docs/architecture/UNIVERSAL_UI_PATH_REVIEW.md`; this test does not claim those specific UI feeds are generic yet.
 */
@RunWith(AndroidJUnit4::class)
class VirtualTrackerUiPathInstrumentedTest {
    private val now = Instant.parse("2026-12-23T12:00:00Z")
    private val nowMs = now.toEpochMilli()
    private val today = LocalDate.of(2026, 12, 23)
    private val zone = ZoneOffset.UTC
    private val dayMs = 86_400_000L

    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun metric(name: String, value: Double, unit: String, atMs: Long, sample: String) =
        VirtualObservationSample(
            metricId = name,
            value = if (unit == "m/s") WearableValue.Scalar(value) else WearableValue.Integer(value.toLong()),
            unit = unit,
            measuredAtMs = atMs,
            receivedAtMs = atMs + 10L,
            sampleId = sample,
        )

    private fun history(
        deviceId: String,
        alpha: Boolean,
    ): List<VirtualObservationSample> = buildList {
        for (d in 0 until 30) {
            val date = today.minusDays((29 - d).toLong())
            val noon = date.atTime(12, 0).toInstant(zone).toEpochMilli()
            if (alpha) {
                add(VirtualObservationSample(
                    "steps", WearableValue.Integer(5_000L + d * 100L), "count", noon,
                    receivedAtMs = noon + 5L, sampleId = "alpha-steps-$d"
                ))
                add(VirtualObservationSample(
                    "resting_heart_rate", WearableValue.Integer(54L + (d % 4)), "bpm",
                    date.atTime(6, 0).toInstant(zone).toEpochMilli(),
                    receivedAtMs = noon + 6L, sampleId = "alpha-rest-$d"
                ))
            } else if (d >= 26) {
                add(VirtualObservationSample(
                    "heart_rate", WearableValue.Integer(80L + d % 3), "bpm", noon,
                    receivedAtMs = noon + 7L, sampleId = "beta-hr-$d"
                ))
                add(VirtualObservationSample(
                    "speed", WearableValue.Scalar(2.0 + d * 0.1), "m/s", noon,
                    receivedAtMs = noon + 8L, sampleId = "beta-speed-$d"
                ))
            }
        }
        // Dense synthetic sport burst in the last minute for the existing 30-second analyzer windows.
        val burstStart = nowMs - 80_000L
        listOf(0L, 10_000L, 20_000L, 30_000L, 40_000L, 50_000L, 60_000L, 70_000L).forEachIndexed { index, offset ->
            val at = burstStart + offset
            add(VirtualObservationSample(
                "heart_rate", WearableValue.Integer(
                    if (alpha) listOf(70L, 72L, 71L, 73L, 74L, 72L, 75L, 73L)[index]
                    else listOf(85L, 86L, 84L, 87L, 85L, 86L, 88L, 87L)[index]
                ), "bpm", at,
                receivedAtMs = at + 15L, sampleId = "${if (alpha) "alpha" else "beta"}-burst-hr-$index"
            ))
            if (!alpha) add(VirtualObservationSample(
                "speed", WearableValue.Scalar(listOf(2.5, 3.0, 2.75, 3.25, 3.0, 2.8, 3.1, 2.9)[index]), "m/s", at,
                receivedAtMs = at + 18L, sampleId = "beta-burst-speed-$index"
            ))
        }
        // Recent heart-rate series for History UI and sport features.
        listOf(-6L, -5L, -4L, -1L).forEachIndexed { index, hours ->
            val at = nowMs + hours * 3_600_000L
            add(VirtualObservationSample(
                "heart_rate", WearableValue.Integer(if (alpha) 70L + index else 85L + index), "bpm", at,
                receivedAtMs = at + 20L, sampleId = "${if (alpha) "alpha" else "beta"}-recent-hr-$index"
            ))
            if (!alpha) add(VirtualObservationSample(
                "speed", WearableValue.Scalar(3.0 + index * 0.25), "m/s", at,
                receivedAtMs = at + 25L, sampleId = "beta-recent-speed-$index"
            ))
        }
        if (alpha) {
            // Last night's stage reports (first opens the night, following reports close intervals).
            val first = nowMs - 8L * 3_600_000L
            listOf(1L, 2L, 3L, 4L).forEachIndexed { index, code ->
                val at = first + index * 30L * 60_000L
                add(VirtualObservationSample(
                    "sleep_level", WearableValue.Integer(code), "profile_code", at,
                    receivedAtMs = at + 30L, sampleId = "alpha-sleep-$index"
                ))
            }
        }
    }

    private fun seed(tracker: VirtualWearableAdapter, context: Context, identityId: String, alpha: Boolean): Int {
        val identity = WearableIdentity(
            identityId,
            advertisedName = if (alpha) "Virtual Alpha (synthetic)" else "Virtual Beta (synthetic)",
            modelHint = "virtual-ui",
        )
        val session = tracker.openSession(identity) as VirtualWearableSession
        val events = ArrayList<WearableEvent>()
        session.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { events += it })
        session.pumpHistory()
        session.close()
        val records = events.filterIsInstance<WearableEvent.Measurement>()
            .mapNotNull { it.observation.toCanonicalObservationRecord() }
        val store = DatabaseCanonicalObservationStore(context)
        val import = store.appendAtomic(records)
        assertTrue(import.committed)
        assertEquals(records.size, import.persistedCount)
        assertEquals(0, import.conflictCount + import.invalidCount + import.storageFailureCount)
        assertTrue(records.all { it.deviceId == identityId && it.receivedAtEpochMillis != null })
        return import.persistedCount
    }

    @Test fun virtualAlphaAndBetaReachProductiveHistorySleepTrendSportAndDashboardModels() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "virtual-tracker-ui-").toFile()
        val context = IsolatedContext(base, root)
        try {
            val clock = VirtualClock(nowMs)
            val alphaHistory = history(VirtualWearableAdapter.ALPHA_ID, alpha = true)
            val betaHistory = history(VirtualWearableAdapter.BETA_ID, alpha = false)
            val tracker = VirtualWearableAdapter(
                clock = clock,
                specs = listOf(
                    VirtualDeviceSpec(
                        identity = WearableIdentity(VirtualWearableAdapter.ALPHA_ID, "Virtual Alpha", "virtual-ui-a"),
                        capabilities = setOf(WearableCapability.HISTORICAL_SYNC),
                        liveMetrics = setOf("heart_rate", "steps"),
                        historicalMetrics = setOf("steps", "resting_heart_rate", "heart_rate", "sleep_level"),
                        history = alphaHistory,
                        historyPageSize = 7,
                    ),
                    VirtualDeviceSpec(
                        identity = WearableIdentity(VirtualWearableAdapter.BETA_ID, "Virtual Beta", "virtual-ui-b"),
                        capabilities = setOf(WearableCapability.HISTORICAL_SYNC),
                        liveMetrics = setOf("heart_rate", "speed"),
                        historicalMetrics = setOf("heart_rate", "speed"),
                        history = betaHistory,
                        historyPageSize = 5,
                    ),
                ),
            )
            val alphaCount = seed(tracker, context, VirtualWearableAdapter.ALPHA_ID, alpha = true)
            val betaCount = seed(tracker, context, VirtualWearableAdapter.BETA_ID, alpha = false)
            assertTrue(alphaCount > 30 && betaCount > 0)

            val repository = HistoricalObservationRepository(context)
            val unifiedRangeStart = nowMs - 31 * dayMs
            CirqaDatabase(context).use { database ->
                val unified = UnifiedMeasurements(database.writableDatabase)
                assertTrue(unified.refreshForRead())

                // Dashboard heart rate + step display model from the productive IMPORT projection.
                val latestHrAt = unified.latest(MeasurementOrigin.IMPORT, "heart_rate", nowMs)
                assertNotNull(latestHrAt)
                assertEquals("latest overall IMPORT HR belongs to Beta's daily sample", nowMs, latestHrAt)
                // Select Alpha explicitly; never mix devices even when both report the same timestamps.
                val latestAlphaHr = repository.read(HistoricalObservationQuery(
                    Instant.ofEpochMilli(nowMs - 7L * 3_600_000L), Instant.ofEpochMilli(nowMs + 1),
                    metric = "heart_rate", deviceId = VirtualWearableAdapter.ALPHA_ID, limit = 500,
                )).observations.maxByOrNull { it.measuredAt }
                assertNotNull("Alpha burst heart-rate must exist", latestAlphaHr)
                assertEquals(nowMs - 10_000L, latestAlphaHr!!.measuredAt.toEpochMilli())
                val latestHr = latestAlphaHr.value
                val todayStart = today.atStartOfDay(zone).toInstant().toEpochMilli()
                val daySteps = unified.points(MeasurementOrigin.IMPORT, "steps", todayStart, nowMs + 1)
                assertTrue(daySteps.isNotEmpty())
                assertEquals("count", daySteps.last().unit)
                val metrics = listOf(
                    DashboardMetric("Herzfrequenz", "${latestHr.toInt()} bpm", "Quelle: IMPORT"),
                    DashboardMetric("Schritte (Tageszähler)", daySteps.last().value.toInt().toString(), "Quelle: IMPORT"),
                    DashboardMetric("Schlaf", "Keine Messdaten", "Keine erfundene Schlafdauer"),
                    DashboardMetric("Schrittziel", "Keine Messdaten", "Kein erfundenes Ziel"),
                )
                val overview = dashboardOverview(metrics)
                assertEquals("${latestHr.toInt()} bpm", overview.vitalSigns.first().value)
                assertEquals(daySteps.last().value.toInt().toString(), overview.steps.value)
                assertTrue(overview.sleep.value == "Keine Messdaten")
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    DashboardOverviewView(AppLanguageSettings.wrap(context)).render(metrics)
                }

                // Generic sleep stages through the existing SleepStages domain (Alpha only; Beta lacks capability).
                val sleepPoints = unified.points(
                    MeasurementOrigin.IMPORT, SleepStages.METRIC, nowMs - 9L * 3_600_000L, nowMs + 1,
                )
                val night = SleepStages.of(sleepPoints)
                assertEquals(4, night.events.size)
                assertEquals(3, SleepStages.segments(night.events).size)
                assertEquals(2, night.events[1].code)
                assertTrue(repository.read(HistoricalObservationQuery(
                    Instant.ofEpochMilli(unifiedRangeStart), Instant.ofEpochMilli(nowMs + 1),
                    metric = SleepStages.METRIC, deviceId = VirtualWearableAdapter.BETA_ID, limit = 5_000,
                )).observations.isEmpty())
                assertTrue("Beta has no step capability; no counter is synthesized", repository.read(
                    HistoricalObservationQuery(
                        Instant.ofEpochMilli(unifiedRangeStart), Instant.ofEpochMilli(nowMs + 1),
                        metric = "steps", deviceId = VirtualWearableAdapter.BETA_ID, limit = 5_000,
                    )
                ).observations.isEmpty())

                // Existing productive History reader (same adapter behind CirqaHistoryReader) shows generic HR in its
                // unified chart series; CIRQA-specific fit/live counts stay empty, as documented.
                val historySnapshot = DatabaseHistoryReadPort(context).read(
                    HistoryReadRequest(HistoryRange.DAY, now, 0, setOf("heart_rate")), null
                )
                val historySeries = historySnapshot.chartSeries?.get("heart_rate")
                assertNotNull("History unified chart series must include canonical IMPORT rows", historySeries)
                assertTrue(historySeries!!.count >= 4)
                assertEquals(0, historySnapshot.liveHeartRateCount)
                assertEquals(0, historySnapshot.fitHeartRateCount)

                // Existing TrendCardDataLoader path via canonical repository rows for Alpha; Beta has no steps/rest.
                val alphaRest = repository.read(HistoricalObservationQuery(
                    Instant.ofEpochMilli(unifiedRangeStart), Instant.ofEpochMilli(nowMs + dayMs),
                    metric = "resting_heart_rate", deviceId = VirtualWearableAdapter.ALPHA_ID, limit = 5_000,
                )).observations.map { it.measuredAt to it.value }
                val alphaSteps = repository.read(HistoricalObservationQuery(
                    Instant.ofEpochMilli(unifiedRangeStart), Instant.ofEpochMilli(nowMs + dayMs),
                    metric = "steps", deviceId = VirtualWearableAdapter.ALPHA_ID, limit = 5_000,
                )).observations.map { it.measuredAt to it.value }
                val alphaTrend = TrendCardDataLoader(TrendCardReadPort { request ->
                    val complete = alphaSteps.filter { !it.first.isBefore(request.historyStart) && it.first.isBefore(request.completeDaysEnd) }
                    val withToday = alphaSteps.filter { !it.first.isBefore(request.historyStart) && it.first.isBefore(request.stepsWithTodayEnd) }
                    val rest = alphaRest.filter { !it.first.isBefore(request.historyStart) && it.first.isBefore(request.completeDaysEnd) }
                    TrendCardReadResult(rest, complete, withToday, emptyList(), emptyList(), emptyList(), emptyList())
                }).load(today, zone)
                assertEquals(7_800.0, alphaTrend.stepsDaily[today.minusDays(1)]!!, 0.0)
                assertEquals(7_900.0, alphaTrend.stepsWithToday[today]!!, 0.0)
                assertEquals(54.0, alphaTrend.restDaily[today.minusDays(1)]!!, 0.0)
                val betaTrend = TrendCardDataLoader(TrendCardReadPort { request ->
                    val betaRows = repository.read(HistoricalObservationQuery(
                        request.historyStart, request.stepsWithTodayEnd,
                        metric = "steps", deviceId = VirtualWearableAdapter.BETA_ID, limit = 5_000,
                    )).observations
                    assertTrue("Beta lacks steps capability", betaRows.isEmpty())
                    TrendCardReadResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
                }).load(today, zone)
                assertTrue(betaTrend.stepsDaily.isEmpty())

                // Sport analysis via the generic port and explicit single-device selection.
                val sportWindow = SportRecognitionSignalsRequest(nowMs - 120_000L, nowMs + 1)
                val alphaPort = HistoricalObservationSportSignalsReadPort(
                    repository, SportSignalDeviceSelection.Single(VirtualWearableAdapter.ALPHA_ID)
                )
                val alphaSignals = alphaPort.read(sportWindow)
                assertEquals(8, alphaSignals.heartRate.size)
                assertEquals(1, alphaSignals.steps.size)
                val alphaVector = SportSignalAnalyzer.vector(
                    sportWindow.startMs, sportWindow.endMs, emptyList(), alphaPort
                )
                assertNotNull(alphaVector)
                assertNotNull(alphaVector!!.get(SportRecognition.Feature.HR_IQR))
                assertNull("Alpha has no speed capability", alphaVector.get(SportRecognition.Feature.SPEED_MEDIAN))
                val betaPort = HistoricalObservationSportSignalsReadPort(
                    repository, SportSignalDeviceSelection.Single(VirtualWearableAdapter.BETA_ID)
                )
                val betaSignals = betaPort.read(sportWindow)
                assertEquals("8 burst samples + Beta's daily noon heart rate", 9, betaSignals.heartRate.size)
                assertEquals("8 burst samples + Beta's daily noon speed", 9, betaSignals.speed.size)
                assertTrue(betaSignals.steps.isEmpty())
                val betaVector = SportSignalAnalyzer.vector(
                    sportWindow.startMs, sportWindow.endMs, emptyList(), betaPort
                )
                assertNotNull(betaVector!!.get(SportRecognition.Feature.SPEED_MEDIAN))
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

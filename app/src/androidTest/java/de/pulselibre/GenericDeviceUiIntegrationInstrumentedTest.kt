package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.activities.HistoricalObservationSportSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportSignalDeviceSelection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Productive generic-device UI paths (Dashboard/History/Sleep/Trend) with explicit device switch and origin display. */
@RunWith(AndroidJUnit4::class)
class GenericDeviceUiIntegrationInstrumentedTest {
    private class PrefIsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getNoBackupFilesDir(): File = root
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val diskName = "s4_${root.name}_$name"
            names += diskName
            return base.getSharedPreferences(diskName, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun clearPrefs() {
            names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        }
    }

    private val zone = ZoneId.systemDefault()
    private val now = Instant.parse("2026-12-23T12:00:00Z")
    private val alpha = de.pulselibre.wearable.virtual.VirtualWearableAdapter.ALPHA_ID
    private val beta = de.pulselibre.wearable.virtual.VirtualWearableAdapter.BETA_ID
    private val dayMs = 86_400_000L

    private fun rec(device: String, metric: String, at: Long, value: Double, unit: String, id: String) =
        CanonicalObservationRecord(device, metric, at, value, unit, id, at + 100L)

    private fun seed(context: Context) {
        val nowMs = now.toEpochMilli()
        val today = now.atZone(zone).toLocalDate()
        val records = ArrayList<CanonicalObservationRecord>()
        records += rec(alpha, "heart_rate", nowMs - 30 * 60_000L, 74.0, "bpm", "a-hr")
        records += rec(beta, "heart_rate", nowMs - 30 * 60_000L, 90.0, "bpm", "b-hr")
        records += rec(alpha, "spo2", nowMs - 15 * 60_000L, 97.0, "percent", "a-spo2")
        records += rec(beta, "spo2", nowMs - 15 * 60_000L, 88.0, "%", "b-spo2")
        records += rec(alpha, "steps", nowMs - 6 * 3_600_000L, 5000.0, "count", "a-steps-today")
        records += rec(alpha, "resting_heart_rate", nowMs - 2 * 3_600_000L, 58.0, "bpm", "a-rest-today")
        records += rec(alpha, "stress", nowMs - 20 * 60_000L, 42.0, "device_scale", "a-stress")
        records += rec(alpha, "active_calories", nowMs - 2 * 3_600_000L, 300.0, "kcal", "a-energy-1")
        records += rec(alpha, "active_calories", nowMs - 30 * 60_000L, 420.0, "kcal", "a-energy-2")
        listOf(-8L, -7L, -6L, -5L).forEachIndexed { i, hours ->
            records += rec(alpha, "sleep_level", nowMs + hours * 3_600_000L, (i + 1).toDouble(), "profile_code", "a-sleep-$i")
        }
        val rollingWeekStartMs = nowMs - 7L * dayMs
        fun priorDayTimestamp(date: LocalDate, localHour: Int): Long =
            date.atTime(localHour, 0).atZone(zone).toInstant().toEpochMilli()
                .coerceAtLeast(rollingWeekStartMs + 60_000L)
        for (d in 1L..7L) {
            val date = today.minusDays(d)
            // Clamp into the rolling now-minus-seven-days query window for every local timezone.
            val afternoon = priorDayTimestamp(date, 14)
            val morning = priorDayTimestamp(date, 6)
            records += rec(alpha, "steps", afternoon, 4_000.0 + d * 100.0, "steps", "a-steps-$d")
            records += rec(alpha, "resting_heart_rate", morning, 55.0 + (d % 4), "bpm", "a-rest-$d")
            records += rec(alpha, "active_calories", afternoon, 250.0 + d * 10.0, "kcal", "a-energy-day-$d")
        }
        assertEquals(records.size, DatabaseCanonicalObservationStore(context).use { it.appendAtomic(records) }.persistedCount)
        putPrefs(context, SpO2DisplaySettings.STORE) {
            putString("age_years", "30")
            putString("height_cm", "175")
            putString("weight_kg", "75")
            putString(EnergyLevelPreferences.FORMULA, "MALE")
            putBoolean(EnergyLevelPreferences.DISPLAY, true)
            putBoolean(EnergyLevelPreferences.GOAL, true)
        }
    }

    private fun putPrefs(context: Context, store: String, block: android.content.SharedPreferences.Editor.() -> Unit) {
        check(context.getSharedPreferences(store, Context.MODE_PRIVATE).edit().apply(block).commit())
    }

    private fun allText(view: View): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView) out += v.text.toString()
            // Canvas-drawn gauge views expose their current value through accessibility contentDescription.
            v.contentDescription?.let { out += it.toString() }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(view)
        return out
    }

    @Test fun genericDevicesReachProductiveDashboardHistorySleepTrendWithExplicitSelectionAndSwitch() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "s4-ui-").toFile()
        val context = PrefIsolatedContext(base, root)
        try {
            seed(context)
            assertTrue(MeasurementDeviceSelectionStore.select(context, alpha))

            // Dashboard: selected Alpha canonical values, explicit origin/quality note, real Android view.
            val alphaDash = CirqaDashboardReader(context).read(now)
            assertEquals(alpha, alphaDash.canonicalDeviceId)
            fun metric(summary: CirqaDashboardReader.Summary, title: String) =
                summary.metrics.single { it.title == title }
            assertEquals("74 bpm", metric(alphaDash, "Herzfrequenz").value)
            val hrNote = metric(alphaDash, "Herzfrequenz").note
            assertTrue(hrNote.contains("IMPORT (unprovenanziert)"))
            assertTrue(hrNote.contains("UNATTESTED"))
            assertTrue(hrNote.contains(alpha))
            assertEquals("5000", metric(alphaDash, "Schritte (Tageszähler)").value)
            assertEquals("58 bpm", metric(alphaDash, "Ruhepuls").value)
            assertEquals("97 %", metric(alphaDash, "Sauerstoffsättigung · SpO₂").value)
            assertEquals("42 / 100", metric(alphaDash, "Stress (Geräteskala)").value)
            assertEquals("Keine Messdaten", metric(alphaDash, "Body Battery (Geräteskala)").value)
            assertEquals(420, alphaDash.energyForecast?.measuredActiveKcal)
            assertTrue(alphaDash.energyForecast?.source?.startsWith("kanonisch (IMPORT") == true)
            var dashboardView: DashboardOverviewView? = null
            val alphaTexts = ArrayList<String>()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val view = DashboardOverviewView(context)
                view.render(alphaDash.metrics)
                dashboardView = view
                alphaTexts += allText(view)
            }
            assertTrue(alphaTexts.any { it.contains("74 bpm") })
            assertNotNull(dashboardView)
            dashboardView = null

            // History: same reader/UI path, selected device only, origin note, IMPORT not relabeled BAND/LIVE.
            val historyAlpha = CirqaHistoryReader(context).read(HistoryRange.DAY, now)
            assertEquals(alpha, historyAlpha.selectedDeviceId)
            assertTrue(historyAlpha.dataOriginNote!!.contains("IMPORT (unprovenanziert)"))
            val hrAlpha = historyAlpha.chartSeries?.get("heart_rate")!!
            assertEquals(1, hrAlpha.count)
            assertEquals(74.0, hrAlpha.buckets.single().median, 0.0)
            assertTrue(historyAlpha.allData.any {
                it.metric == "heart_rate" && it.origin == MeasurementOrigin.IMPORT && it.count == 1 && it.mean == 74.0
            })

            // Sleep: Alpha points from canonical store; code list remains profile_code.
            val sleepAlpha = DatabaseSleepStageReadPort(context).read(
                SleepStageReadRequest(now.toEpochMilli() - 10L * 3_600_000L, now.toEpochMilli() + 1)
            )
            assertEquals(4, sleepAlpha.size)
            assertTrue(sleepAlpha.all { it.unit == "profile_code" })
            assertEquals(3, SleepStages.segments(SleepStages.of(sleepAlpha).events).size)

            // Trend: canonical Alpha rows through existing TrendCardDataLoader/model, with origin note.
            val trendPort = DatabaseTrendCardReadPort(context)
            val trendRequest = TrendCardReadRequest(
                historyStart = now.minusSeconds(180L * 86_400L),
                completeDaysEnd = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant(),
                stepsWithTodayEnd = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant(),
                bandWeekStartMs = now.toEpochMilli() - 7L * dayMs,
                bandWeekEndMs = now.toEpochMilli(),
            )
            val trendAlpha = trendPort.read(trendRequest)
            assertEquals(7, trendAlpha.restingPulseRows.size)
            assertTrue(trendAlpha.stepsRows.isNotEmpty())
            assertEquals(5000.0, trendAlpha.stepsWithTodayRows.last().second, 0.0)
            assertEquals(9, trendAlpha.activeCalories.size) // 2 today + 7 prior canonical active-calorie rows
            val trendNote = requireNotNull(trendAlpha.dataOriginNote)
            assertTrue(trendNote.contains(alpha))
            assertTrue(trendNote.contains("IMPORT (unprovenanziert)"))
            val trendData = TrendCardDataLoader(trendPort).load(now.atZone(zone).toLocalDate(), zone)
            assertEquals(4100.0, trendData.stepsDaily[now.atZone(zone).toLocalDate().minusDays(1)]!!, 0.0)
            assertTrue(requireNotNull(trendData.dataOriginNote).contains(alpha))

            // Switch explicitly to Beta: no data from Alpha may leak; missing capabilities stay missing (never zero).
            assertTrue(MeasurementDeviceSelectionStore.select(context, beta))
            val betaDash = CirqaDashboardReader(context).read(now)
            assertEquals(beta, betaDash.canonicalDeviceId)
            assertEquals("90 bpm", metric(betaDash, "Herzfrequenz").value)
            assertEquals("88 %", metric(betaDash, "Sauerstoffsättigung · SpO₂").value)
            assertEquals("Keine Messdaten", metric(betaDash, "Schritte (Tageszähler)").value)
            assertEquals("Keine Messdaten", metric(betaDash, "Ruhepuls").value)
            assertNull(betaDash.energyForecast?.measuredActiveKcal)
            assertEquals("active_energy_missing", betaDash.energyForecast?.reason)
            val betaTexts = ArrayList<String>()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val view = DashboardOverviewView(context)
                view.render(betaDash.metrics)
                betaTexts += allText(view)
            }
            assertTrue(betaTexts.any { it.contains("90 bpm") })
            assertFalse(betaTexts.any { it.contains("74 bpm") })

            val historyBeta = CirqaHistoryReader(context).read(HistoryRange.DAY, now)
            assertEquals(beta, historyBeta.selectedDeviceId)
            val hrBeta = historyBeta.chartSeries?.get("heart_rate")!!
            assertEquals(1, hrBeta.count)
            assertEquals(90.0, hrBeta.buckets.single().median, 0.0)
            assertTrue(historyBeta.allData.all { it.origin == MeasurementOrigin.IMPORT })
            assertTrue(DatabaseSleepStageReadPort(context).read(
                SleepStageReadRequest(now.toEpochMilli() - 10L * 3_600_000L, now.toEpochMilli() + 1)
            ).isEmpty())
            val trendBeta = trendPort.read(trendRequest)
            assertTrue(trendBeta.restingPulseRows.isEmpty() && trendBeta.stepsRows.isEmpty() && trendBeta.activeCalories.isEmpty())
            assertTrue(requireNotNull(trendBeta.dataOriginNote).contains("keine Daten"))

            // Clearing selection returns to the unchanged CIRQA default path (no canonical values mixed in).
            assertTrue(MeasurementDeviceSelectionStore.clear(context))
            val default = CirqaDashboardReader(context).read(now)
            assertNull(default.canonicalDeviceId)
            assertEquals("Keine Messdaten", metric(default, "Herzfrequenz").value)
            assertTrue(default.metrics.none { it.note.contains("IMPORT (unprovenanziert)") })
        } finally {
            context.clearPrefs()
            root.deleteRecursively()
        }
    }

    @Test fun canonicalAlphaBetaBackupRestoreReachesProductiveUiAfterExplicitReselection() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = Files.createTempDirectory(base.cacheDir.toPath(), "s4-restore-src-").toFile()
        val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "s4-restore-tgt-").toFile()
        val source = PrefIsolatedContext(base, sourceRoot)
        val target = PrefIsolatedContext(base, targetRoot)
        try {
            seed(source)
            assertTrue(MeasurementDeviceSelectionStore.select(source, alpha))
            val archive = ByteArrayOutputStream()
            DatabaseBackup.write(source, archive)
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive.toByteArray())).use { plan ->
                DatabaseBackup.restore(target, plan)
            }
            // Selection stays local non-portable UI state; canonical Alpha/Beta rows are restored and
            // become visible again as soon as the user explicitly selects the device.
            assertNull(MeasurementDeviceSelectionStore.selectedDeviceId(target))
            assertTrue(MeasurementDeviceSelectionStore.select(target, alpha))
            val alphaDash = CirqaDashboardReader(target).read(now)
            assertEquals(alpha, alphaDash.canonicalDeviceId)
            assertEquals("74 bpm", alphaDash.metrics.single { it.title == "Herzfrequenz" }.value)
            assertEquals("97 %", alphaDash.metrics.single { it.title == "Sauerstoffsättigung · SpO₂" }.value)
            val alphaHistory = CirqaHistoryReader(target).read(HistoryRange.DAY, now)
            assertEquals(alpha, alphaHistory.selectedDeviceId)
            assertEquals(74.0, alphaHistory.chartSeries?.get("heart_rate")?.buckets?.single()?.median ?: Double.NaN, 0.0)
            assertTrue(DatabaseSleepStageReadPort(target).read(
                SleepStageReadRequest(now.toEpochMilli() - 10L * 3_600_000L, now.toEpochMilli() + 1)
            ).isNotEmpty())
            assertTrue(MeasurementDeviceSelectionStore.select(target, beta))
            val betaDash = CirqaDashboardReader(target).read(now)
            assertEquals(beta, betaDash.canonicalDeviceId)
            assertEquals("90 bpm", betaDash.metrics.single { it.title == "Herzfrequenz" }.value)
            assertEquals("88 %", betaDash.metrics.single { it.title == "Sauerstoffsättigung · SpO₂" }.value)
            assertEquals("Keine Messdaten", betaDash.metrics.single { it.title == "Schritte (Tageszähler)" }.value)
            assertNull(betaDash.energyForecast?.measuredActiveKcal)
            assertEquals("active_energy_missing", betaDash.energyForecast?.reason)
        } finally {
            source.clearPrefs()
            target.clearPrefs()
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }


    @Test fun genericProvenanceAndQualityRemainVisibleInProductiveReadersAfterBackupRestore() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = Files.createTempDirectory(base.cacheDir.toPath(), "s2-ui-src-").toFile()
        val targetRoot = Files.createTempDirectory(base.cacheDir.toPath(), "s2-ui-tgt-").toFile()
        val source = PrefIsolatedContext(base, sourceRoot)
        val target = PrefIsolatedContext(base, targetRoot)
        val nowMs = now.toEpochMilli()
        val prov = GenericObservationProvenance(
            vendor = "acme-ui", protocol = "acme-ui-protocol", decoderVersion = "ui-dec-7",
            sourceKind = GenericObservationSourceKind.HISTORY, qualityCode = "UNATTESTED",
            timeBasis = "DEVICE_CLOCK", schemaVersion = 1,
        )
        try {
            val records = listOf(
                CanonicalObservationRecord(alpha, "heart_rate", nowMs - 30 * 60_000L, 77.0, "bpm", "prov-hr", nowMs, prov),
                CanonicalObservationRecord(
                    alpha, "resting_heart_rate", nowMs - 3 * 60 * 60_000L, 57.0, "bpm", "prov-rest", nowMs,
                    prov.copy(sourceKind = GenericObservationSourceKind.LIVE),
                ),
                // Stress is read by the TrendCard port inside its current band-week window, so its provenance is visible there.
                CanonicalObservationRecord(
                    alpha, "stress", nowMs - 15 * 60_000L, 33.0, "device_scale", "prov-stress", nowMs,
                    prov.copy(sourceKind = GenericObservationSourceKind.LIVE),
                ),
            )
            assertTrue(DatabaseCanonicalObservationStore(source).use { it.appendAtomic(records) }.committed)
            assertTrue(MeasurementDeviceSelectionStore.select(source, alpha))

            fun assertVisible(context: Context) {
                val repo = HistoricalObservationRepository(context)
                val rows = repo.read(HistoricalObservationQuery(now.minusSeconds(4 * 3600L), now.plusSeconds(1), limit = 100))
                    .observations.associateBy { it.sampleId }
                assertEquals(setOf("prov-hr", "prov-rest", "prov-stress"), rows.keys)
                assertTrue(rows.values.all {
                    it.source == HistoricalObservationSource.GENERIC && it.provenance == null &&
                        it.genericProvenance?.vendor == "acme-ui" &&
                        it.genericProvenance?.protocol == "acme-ui-protocol" &&
                        it.genericProvenance?.decoderVersion == "ui-dec-7" &&
                        it.genericProvenance?.qualityCode == "UNATTESTED" &&
                        it.genericProvenance?.timeBasis == "DEVICE_CLOCK" &&
                        it.genericProvenance?.schemaVersion == 1
                })
                val dash = CirqaDashboardReader(context).read(now)
                val hr = dash.metrics.single { it.title == "Herzfrequenz" }
                assertEquals("77 bpm", hr.value)
                assertTrue(hr.note.contains("IMPORT (acme-ui · acme-ui-protocol · HISTORY)"))
                assertTrue(hr.note.contains("Qualität: UNATTESTED"))
                assertFalse(hr.note.contains("FIT"))
                val history = CirqaHistoryReader(context).read(HistoryRange.DAY, now)
                assertEquals(alpha, history.selectedDeviceId)
                val historyNote = requireNotNull(history.dataOriginNote)
                assertTrue(historyNote.contains("acme-ui"))
                assertTrue(historyNote.contains("acme-ui-protocol"))
                assertTrue(historyNote.contains("Qualität UNATTESTED"))
                assertTrue(history.allData.all { it.origin == MeasurementOrigin.IMPORT })
                val trend = DatabaseTrendCardReadPort(context).read(TrendCardReadRequest(
                    historyStart = now.minusSeconds(180L * 86_400L),
                    completeDaysEnd = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant(),
                    stepsWithTodayEnd = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant(),
                    bandWeekStartMs = nowMs - 7L * dayMs, bandWeekEndMs = nowMs + 1L,
                ))
                val trendNote = requireNotNull(trend.dataOriginNote)
                assertTrue(trendNote.contains("acme-ui"))
                assertTrue(trendNote.contains("LIVE"))
                assertTrue(trendNote.contains("Qualität UNATTESTED"))
            }
            assertVisible(source)
            val archive = java.io.ByteArrayOutputStream()
            DatabaseBackup.write(source, archive)
            DatabaseBackup.prepareRestore(target, java.io.ByteArrayInputStream(archive.toByteArray())).use { plan ->
                assertEquals(3L, plan.genericProvenance)
                DatabaseBackup.restore(target, plan)
            }
            assertTrue(MeasurementDeviceSelectionStore.select(target, alpha))
            assertVisible(target)
        } finally {
            source.clearPrefs()
            target.clearPrefs()
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }

}

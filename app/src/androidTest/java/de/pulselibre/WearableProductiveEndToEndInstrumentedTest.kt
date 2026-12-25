package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.activities.HistoricalObservationSportSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportSignalDeviceSelection
import de.pulselibre.ui.settings.PersonalSettings
import de.pulselibre.wearable.core.WearableAdapter
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableMetadataValue
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableValue
import de.pulselibre.wearable.virtual.VirtualClock
import de.pulselibre.wearable.virtual.VirtualDeviceSpec
import de.pulselibre.wearable.virtual.VirtualObservationSample
import de.pulselibre.wearable.virtual.VirtualWearableAdapter
import de.pulselibre.wearable.virtual.VirtualWearableSession
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Welle 15B Quest 5: Alpha/Beta through the same productive composition layer used by the app. Synthetic isolated
 * observations only; no hardware/production data. Uses real PersonalSettings dialog interactions for selection.
 */
@RunWith(AndroidJUnit4::class)
class WearableProductiveEndToEndInstrumentedTest {
    private val dayMs = 86_400_000L
    private val hourMs = 3_600_000L

    private class IsolatedContext(
        private val base: Context,
        private val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
        private val names = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val diskName = "${prefix}_$name"
            names += diskName
            return base.getSharedPreferences(diskName, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        override fun createConfigurationContext(overrideConfiguration: android.content.res.Configuration): Context {
            val configured = baseContext.createConfigurationContext(overrideConfiguration)
            val owner = this
            return object : ContextWrapper(configured) {
                override fun getApplicationContext(): Context = owner
                override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                    owner.getSharedPreferences(name, mode)
            }
        }
        fun clearPrefs() { names.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() } }
    }

    private class IsolatedActivityContext(
        private val activity: android.app.Activity,
        private val isolated: Context,
    ) : ContextWrapper(activity) {
        override fun getApplicationContext(): Context = isolated
    }

    private fun sample(metric: String, value: WearableValue, unit: String, at: Long, id: String) =
        VirtualObservationSample(metric, value, unit, at, receivedAtMs = at + 100L, sampleId = id)

    private fun alphaSpec(id: String, base: Long, zone: ZoneId): VirtualDeviceSpec {
        val today = Instant.ofEpochMilli(base).atZone(zone).toLocalDate()
        val history = ArrayList<VirtualObservationSample>()
        history += sample("sleep_level", WearableValue.Integer(1), "profile_code", base - 6 * hourMs, "$id-sleep-0")
        history += sample("sleep_level", WearableValue.Integer(2), "profile_code", base - 5 * hourMs, "$id-sleep-1")
        history += sample("sleep_level", WearableValue.Integer(3), "profile_code", base - 4 * hourMs, "$id-sleep-2")
        history += sample("heart_rate", WearableValue.Integer(70), "bpm", base - 5 * hourMs, "$id-hr-0")
        history += sample("heart_rate", WearableValue.Integer(72), "bpm", base - 4 * hourMs, "$id-hr-1")
        history += sample("heart_rate", WearableValue.Integer(74), "bpm", base - 3 * hourMs, "$id-hr-2")
        history += sample("steps", WearableValue.Integer(1000), "count", base - 5 * hourMs, "$id-steps-0")
        for (d in 1L..7L) {
            val noon = today.minusDays(d).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val morning = today.minusDays(d).atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
            history += sample("steps", WearableValue.Integer(4_000 + d * 100), "count", noon, "$id-day-steps-$d")
            history += sample("resting_heart_rate", WearableValue.Integer(55 + (d % 4)), "bpm", morning, "$id-day-rhr-$d")
        }
        return VirtualDeviceSpec(
            identity = WearableIdentity(id, advertisedName = "Virtual Alpha E2E", modelHint = "virtual-e2e-alpha"),
            capabilities = setOf(
                WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA, WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL,
            ),
            liveMetrics = setOf("heart_rate", "steps"),
            historicalMetrics = setOf("heart_rate", "steps", "sleep_level", "resting_heart_rate"),
            history = history,
            historyPageSize = 4,
            metadata = listOf(WearableMetadataValue("manufacturer", "Virtual E2E", source = "E2E_SYNTHETIC", observedAtEpochMillis = base)),
        )
    }

    private fun betaSpec(id: String, base: Long): VirtualDeviceSpec {
        val history = listOf(
            sample("heart_rate", WearableValue.Integer(88), "bpm", base - 2 * hourMs, "$id-hr-0"),
            sample("speed", WearableValue.Scalar(2.5), "m/s", base - 2 * hourMs, "$id-speed-0"),
        )
        return VirtualDeviceSpec(
            identity = WearableIdentity(id, advertisedName = "Virtual Beta E2E", modelHint = "virtual-e2e-beta"),
            capabilities = setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
            liveMetrics = setOf("heart_rate", "speed"),
            historicalMetrics = setOf("heart_rate", "speed"),
            history = history,
            historyPageSize = 2,
        )
    }

    private fun adapter(name: String, clock: VirtualClock, specs: List<VirtualDeviceSpec>) =
        VirtualWearableAdapter(id = "e2e-adapter-$name", protocolId = "e2e-protocol-$name", clock = clock, specs = specs)

    private fun historyReport(observer: List<CanonicalWearableWriteEvent>): CanonicalObservationWriteReport? =
        observer.filterIsInstance<CanonicalWearableWriteEvent.History>().lastOrNull()?.report

    private fun syncAndPump(session: CanonicalWearableSession, forwarded: MutableList<WearableEvent>, raw: VirtualWearableSession) {
        session.syncHistory(WearableSyncReason.MANUAL, WearableEventListener { forwarded += it })
        raw.pumpHistory()
    }

    private fun countDeviceRows(context: Context, deviceId: String): Long =
        CirqaDatabase(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM observations WHERE device_id = ?", arrayOf(deviceId))
                .use { it.moveToFirst(); it.getLong(0) }
        }

    private fun cleanupDevices(context: Context, deviceIds: Collection<String>) {
        try {
            CirqaDatabase(context).use { helper ->
                val db = helper.writableDatabase
                deviceIds.forEach { id ->
                    db.execSQL("DELETE FROM observations WHERE device_id = ?", arrayOf(id))
                }
            }
        } catch (_: Exception) { }
    }

    private fun awaitSelectedDevice(context: Context, expected: String?, timeoutMs: Long = 8_000L) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (MeasurementDeviceSelectionStore.selectedDeviceId(context) == expected) return
            Thread.sleep(25)
        }
        assertEquals(expected, MeasurementDeviceSelectionStore.selectedDeviceId(context))
    }

    private fun awaitDeviceOption(dialog: androidx.appcompat.app.AlertDialog, tag: String, timeoutMs: Long = 8_000L): View {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var found: View? = null
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            instrumentation.runOnMainSync { found = dialog.window?.decorView?.findViewWithTag(tag) }
            if (found != null) return found!!
            Thread.sleep(25)
        }
        throw AssertionError("device option $tag not found within ${timeoutMs}ms")
    }

    private fun allTexts(view: View): List<String> = buildList {
        fun walk(v: View) {
            if (v is TextView) add(v.text.toString())
            v.contentDescription?.toString()?.let { add(it) }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(view)
    }

    @Test
    fun alphaBetaProductiveSessionsUiSelectionAllReadPathsMissingCapabilitiesAndControlledClose() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(baseContext.cacheDir.toPath(), "q5-e2e-ui-").toFile()
        val suffix = System.nanoTime().toString()
        val isolated = IsolatedContext(baseContext, root, "q5ui-$suffix")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val alphaId = "e2e-alpha-$suffix"
        val betaId = "e2e-beta-$suffix"
        val conflictId = "e2e-conflict-$suffix"
        val uncertainId = "e2e-uncertain-$suffix"
        val cleanup = listOf(alphaId, betaId, conflictId, uncertainId)
        val base = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val now = Instant.ofEpochMilli(base + 2_000L)
        val clock = VirtualClock(base)
        val alphaDevice = alphaSpec(alphaId, base, zone)
        val betaDevice = betaSpec(betaId, base)
        val mainAdapter = adapter("main-$suffix", clock, listOf(alphaDevice, betaDevice))
        val registry = WearableAdapterRegistry(listOf(mainAdapter))
        val alphaSessionRef = arrayOfNulls<CanonicalWearableSession>(1)
        val betaSessionRef = arrayOfNulls<CanonicalWearableSession>(1)

        try {
            MeasurementDeviceSelectionStore.clear(isolated)
            // Live recording + history import through the productive composition layer.
            val alphaObserver = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val alphaSession = WearableAdapters.openCanonicalSession(
                isolated, WearableIdentity(alphaId), { alphaObserver += it }, registry,
            ) as CanonicalWearableSession
            alphaSessionRef[0] = alphaSession
            val alphaRaw = alphaSession.underlying as VirtualWearableSession
            val alphaForwarded = CopyOnWriteArrayList<WearableEvent>()
            alphaSession.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { alphaForwarded += it })
            assertTrue(alphaRaw.emitLive("heart_rate", WearableValue.Integer(74), "bpm", measuredAtMs = base - 60_000L, receivedAtMs = base))
            assertTrue(alphaRaw.emitLive("steps", WearableValue.Integer(1234), "count", measuredAtMs = base - 60_000L, receivedAtMs = base))
            val alphaLive = alphaObserver.filterIsInstance<CanonicalWearableWriteEvent.Live>()
            assertEquals("observer events: $alphaObserver", 2, alphaLive.size)
            assertTrue(alphaLive.all { it.outcome is CanonicalObservationWriteOutcome.Inserted })
            assertEquals(2, alphaForwarded.count { it is WearableEvent.Measurement })

            syncAndPump(alphaSession, alphaForwarded, alphaRaw)
            val alphaHistory = alphaObserver.filterIsInstance<CanonicalWearableWriteEvent.History>().single()
            assertTrue(alphaHistory.report.committed)
            assertTrue(alphaHistory.records.any { it.metric == "sleep_level" })
            assertTrue(alphaForwarded.any { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            // Identical re-import via a second productive session is idempotent.
            val duplicateObserver = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val duplicateSession = WearableAdapters.openCanonicalSession(
                isolated, WearableIdentity(alphaId), { duplicateObserver += it }, registry,
            ) as CanonicalWearableSession
            val duplicateRaw = duplicateSession.underlying as VirtualWearableSession
            val duplicateForwarded = CopyOnWriteArrayList<WearableEvent>()
            duplicateSession.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { duplicateForwarded += it })
            syncAndPump(duplicateSession, duplicateForwarded, duplicateRaw)
            val duplicateReport = historyReport(duplicateObserver)!!
            assertTrue(duplicateReport.committed)
            assertEquals(0, duplicateReport.persistedCount)
            assertTrue(duplicateReport.identicalDuplicateCount > 0)
            duplicateSession.close()

            val betaObserver = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val betaSession = WearableAdapters.openCanonicalSession(
                isolated, WearableIdentity(betaId), { betaObserver += it }, registry,
            ) as CanonicalWearableSession
            betaSessionRef[0] = betaSession
            val betaRaw = betaSession.underlying as VirtualWearableSession
            val betaForwarded = CopyOnWriteArrayList<WearableEvent>()
            betaSession.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { betaForwarded += it })
            assertTrue(betaRaw.emitLive("heart_rate", WearableValue.Integer(90), "bpm", measuredAtMs = base - 30_000L, receivedAtMs = base))
            syncAndPump(betaSession, betaForwarded, betaRaw)
            assertTrue(betaObserver.any { it is CanonicalWearableWriteEvent.History && it.report.committed })
            assertTrue(betaRaw.emitLive("sleep_level", WearableValue.Integer(2), "profile_code", measuredAtMs = base - 20_000L, receivedAtMs = base).not())

            // Conflict through productive history import: whole batch rolls back, no partial overwrite.
            val conflictSample = "conflict-$suffix"
            val conflictIdentity = WearableIdentity(conflictId)
            val conflictSpec1 = VirtualDeviceSpec(
                identity = conflictIdentity, capabilities = setOf(WearableCapability.HISTORICAL_SYNC),
                liveMetrics = emptySet(), historicalMetrics = setOf("heart_rate"),
                history = listOf(sample("heart_rate", WearableValue.Integer(70), "bpm", base - hourMs, conflictSample)),
            )
            val conflictAdapter1 = adapter("conflict1-$suffix", VirtualClock(base), listOf(conflictSpec1))
            val conflictObs1 = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val conflictSession1 = WearableAdapters.openCanonicalSession(
                isolated, conflictIdentity, { conflictObs1 += it }, WearableAdapterRegistry(listOf(conflictAdapter1)),
            ) as CanonicalWearableSession
            val conflictRaw1 = conflictSession1.underlying as VirtualWearableSession
            val conflictForwarded1 = CopyOnWriteArrayList<WearableEvent>()
            syncAndPump(conflictSession1, conflictForwarded1, conflictRaw1)
            assertEquals(1, historyReport(conflictObs1)!!.persistedCount)
            conflictSession1.close()

            val conflictSpec2 = conflictSpec1.copy(
                history = listOf(sample("heart_rate", WearableValue.Integer(71), "bpm", base - hourMs, conflictSample)),
            )
            val conflictAdapter2 = adapter("conflict2-$suffix", VirtualClock(base), listOf(conflictSpec2))
            val conflictObs2 = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val conflictSession2 = WearableAdapters.openCanonicalSession(
                isolated, conflictIdentity, { conflictObs2 += it }, WearableAdapterRegistry(listOf(conflictAdapter2)),
            ) as CanonicalWearableSession
            val conflictRaw2 = conflictSession2.underlying as VirtualWearableSession
            val conflictForwarded2 = CopyOnWriteArrayList<WearableEvent>()
            syncAndPump(conflictSession2, conflictForwarded2, conflictRaw2)
            val conflictReport = historyReport(conflictObs2)!!
            assertFalse(conflictReport.committed)
            assertEquals(1, conflictReport.conflictCount)
            assertEquals(0, conflictReport.persistedCount)
            assertTrue(conflictForwarded2.any { it is WearableEvent.Failed && it.operation == WearableOperation.HISTORICAL_SYNC })
            assertFalse(conflictForwarded2.any { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
            HistoricalObservationRepository(isolated).read(
                HistoricalObservationQuery(Instant.ofEpochMilli(base - hourMs - 1), Instant.ofEpochMilli(base - hourMs + 1),
                    deviceId = conflictId, limit = 100)
            ).observations.single().let { assertEquals(70.0, it.value, 0.0) }
            conflictSession2.close()

            // PersistenceUncertain: adapter event is still forwarded, but no row is invented.
            val uncertainSpec = VirtualDeviceSpec(
                identity = WearableIdentity(uncertainId),
                capabilities = setOf(WearableCapability.LIVE_METRICS),
                liveMetrics = setOf("heart_rate"), historicalMetrics = setOf("heart_rate"),
            )
            val uncertainAdapter = adapter("uncertain-$suffix", VirtualClock(base), listOf(uncertainSpec))
            val realStore = DatabaseCanonicalObservationStore(isolated)
            val uncertainPort = object : CanonicalObservationLiveWritePort {
                override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome =
                    CanonicalObservationWriteOutcome.PersistenceUncertain(0, observation, "simulated_commit_unknown")
            }
            val uncertainRecorder = WearableCanonicalRecorder(isolated, livePort = uncertainPort, historyPort = realStore)
            val uncertainObs = CopyOnWriteArrayList<CanonicalWearableWriteEvent>()
            val uncertainSession = uncertainRecorder.openSession(
                WearableAdapterRegistry(listOf(uncertainAdapter)), WearableIdentity(uncertainId), { uncertainObs += it },
            ) as CanonicalWearableSession
            val uncertainRaw = uncertainSession.underlying as VirtualWearableSession
            val uncertainForwarded = CopyOnWriteArrayList<WearableEvent>()
            uncertainSession.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { uncertainForwarded += it })
            assertTrue(uncertainRaw.emitLive("heart_rate", WearableValue.Integer(80), "bpm", measuredAtMs = base - 10_000L, receivedAtMs = base))
            val uncertainLive = uncertainObs.filterIsInstance<CanonicalWearableWriteEvent.Live>().single()
            assertTrue(uncertainLive.outcome is CanonicalObservationWriteOutcome.PersistenceUncertain)
            assertEquals(1, uncertainForwarded.count { it is WearableEvent.Measurement })
            assertEquals(0L, countDeviceRows(isolated, uncertainId))
            uncertainSession.close()

            // Real dialog interaction selects Alpha; missing Beta metadata capability is transparent.
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { PersonalSettings.show(IsolatedActivityContext(it, isolated), deviceRegistry = registry) }
                val dialog = DialogTestSupport.awaitDialog("Messgerät")
                val alphaOption = awaitDeviceOption(dialog, "settings_device_option_$alphaId")
                instrumentation.runOnMainSync { alphaOption.performClick() }
                awaitSelectedDevice(isolated, alphaId)
                instrumentation.runOnMainSync { dialog.dismiss() }
            }

            val dashAlpha = CirqaDashboardReader(isolated).read(now)
            assertEquals(alphaId, dashAlpha.canonicalDeviceId)
            val hrAlpha = dashAlpha.metrics.single { it.title == "Herzfrequenz" }
            assertEquals("74 bpm", hrAlpha.value)
            assertTrue(hrAlpha.note.contains("IMPORT") && hrAlpha.note.contains(alphaId) && hrAlpha.note.contains("UNATTESTED"))
            val historyAlpha = CirqaHistoryReader(isolated).read(HistoryRange.DAY, now)
            assertEquals(alphaId, historyAlpha.selectedDeviceId)
            assertTrue(historyAlpha.allData.any { it.metric == "heart_rate" && it.origin == MeasurementOrigin.IMPORT })
            val sleepAlpha = DatabaseSleepStageReadPort(isolated).read(SleepStageReadRequest(base - dayMs, base + 2_000L))
            assertTrue(sleepAlpha.isNotEmpty())
            assertTrue(sleepAlpha.all { it.origin == ProjectionOrigin.GENERIC_IMPORT && it.qualityCode == "UNATTESTED" })
            assertTrue(SleepStages.segments(SleepStages.of(sleepAlpha).events).isNotEmpty())
            val trendRequest = TrendCardReadRequest(
                historyStart = now.minusSeconds(180L * 86_400L),
                completeDaysEnd = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant(),
                stepsWithTodayEnd = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant(),
                bandWeekStartMs = base - 7 * dayMs, bandWeekEndMs = base + 2_000L,
            )
            val trendPort = DatabaseTrendCardReadPort(isolated)
            val trendAlpha = trendPort.read(trendRequest)
            assertTrue(trendAlpha.restingPulseRows.isNotEmpty() && trendAlpha.stepsRows.isNotEmpty())
            assertTrue(trendAlpha.dataOriginNote!!.contains(alphaId))
            val trendDataAlpha = TrendCardDataLoader(trendPort).load(now.atZone(zone).toLocalDate(), zone)
            assertTrue(trendDataAlpha.restDaily.isNotEmpty())
            val signalsAlpha = HistoricalObservationSportSignalsReadPort(
                HistoricalObservationRepository(isolated), SportSignalDeviceSelection.Single(alphaId),
            ).read(SportRecognitionSignalsRequest(base - dayMs, base + 2_000L))
            assertTrue(signalsAlpha.heartRate.isNotEmpty() && signalsAlpha.steps.isNotEmpty() && signalsAlpha.speed.isEmpty())

            // Sleep UI provenance for generic data: never band FIT, shows stored origin/quality.
            SleepCardCache.invalidate()
            lateinit var sleepView: DashboardOverviewView
            instrumentation.runOnMainSync {
                sleepView = DashboardOverviewView(AppLanguageSettings.wrap(isolated),
                    SleepStageReadPort { DatabaseSleepStageReadPort(isolated).read(it) })
                sleepView.render(emptyList())
            }
            val deadline = System.currentTimeMillis() + 5_000L
            while (SleepCardCache.snapshot().nights == null && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertNotNull(SleepCardCache.snapshot().nights)
            instrumentation.runOnMainSync { sleepView.render(emptyList()) }
            val texts = allTexts(sleepView)
            assertTrue("sleep provenance missing: $texts",
                texts.any { it.contains("IMPORT (virtual-synthetic") && it.contains("UNATTESTED") })
            assertTrue("origin/quality line missing: $texts",
                texts.any { it.contains("IMPORT (virtual-synthetic") && it.contains("UNATTESTED") &&
                    (it.contains("Herkunft:") || it.contains("Origin:")) })
            assertFalse(texts.any { it.contains("Schlafstufen vom Band (FIT)") || it.contains("Sleep stages from the band (FIT)") })

            // Device switch while dashboard/history refreshes are in flight: no mixed results.
            val pool = Executors.newFixedThreadPool(4)
            val start = CountDownLatch(1)
            val dashResults = CopyOnWriteArrayList<Pair<String?, String>>()
            val historyResults = CopyOnWriteArrayList<Pair<String?, Boolean>>()
            val errors = CopyOnWriteArrayList<Throwable>()
            try {
                val tasks = (0 until 4).map { index ->
                    pool.submit {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            repeat(6) {
                                if (index % 2 == 0) {
                                    val summary = CirqaDashboardReader(isolated).read(now)
                                    dashResults += summary.canonicalDeviceId to
                                        summary.metrics.single { it.title == "Herzfrequenz" }.value
                                } else {
                                    val history = CirqaHistoryReader(isolated).read(HistoryRange.DAY, now)
                                    historyResults += history.selectedDeviceId to
                                        history.allData.all { it.origin == MeasurementOrigin.IMPORT }
                                }
                            }
                        } catch (t: Throwable) { errors += t }
                    }
                }
                start.countDown()
                repeat(8) { i ->
                    Thread.sleep(30)
                    val chosen = if (i % 2 == 0) betaId else alphaId
                    assertTrue(MeasurementDeviceSelectionStore.select(isolated, chosen))
                }
                tasks.forEach { it.get(30, TimeUnit.SECONDS) }
                assertTrue("refresh errors: $errors", errors.isEmpty())
                assertTrue(dashResults.isNotEmpty() && historyResults.isNotEmpty())
                assertTrue(dashResults.all { (id, hr) ->
                    (id == alphaId && hr == "74 bpm") || (id == betaId && hr == "90 bpm")
                })
                assertTrue(historyResults.all { (id, importOnly) -> (id == alphaId || id == betaId) && importOnly })
            } finally { pool.shutdownNow() }

            // Real UI selection to Beta, then missing sleep capability and missing metadata capability are transparent.
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { PersonalSettings.show(IsolatedActivityContext(it, isolated), deviceRegistry = registry) }
                val dialog = DialogTestSupport.awaitDialog("Messgerät")
                val betaOption = awaitDeviceOption(dialog, "settings_device_option_$betaId")
                instrumentation.runOnMainSync { betaOption.performClick() }
                awaitSelectedDevice(isolated, betaId)
                instrumentation.runOnMainSync { dialog.dismiss() }
            }
            val dashBeta = CirqaDashboardReader(isolated).read(now)
            assertEquals(betaId, dashBeta.canonicalDeviceId)
            assertEquals("90 bpm", dashBeta.metrics.single { it.title == "Herzfrequenz" }.value)
            assertTrue(DatabaseSleepStageReadPort(isolated).read(SleepStageReadRequest(base - dayMs, base + 2_000L)).isEmpty())
            SleepCardCache.invalidate()
            instrumentation.runOnMainSync {
                sleepView = DashboardOverviewView(AppLanguageSettings.wrap(isolated),
                    SleepStageReadPort { DatabaseSleepStageReadPort(isolated).read(it) })
                sleepView.render(emptyList())
            }
            val missingDeadline = System.currentTimeMillis() + 5_000L
            while (SleepCardCache.snapshot().nights == null && System.currentTimeMillis() < missingDeadline) Thread.sleep(20)
            instrumentation.runOnMainSync { sleepView.render(emptyList()) }
            val noStages = sleepView.findViewWithTag<TextView>("sleep_device_no_stages")
            assertNotNull(noStages)
            assertTrue(noStages.text.toString().contains(betaId))
            val betaTrend = trendPort.read(trendRequest)
            assertTrue(betaTrend.restingPulseRows.isEmpty() && betaTrend.stepsRows.isEmpty())
            val signalsBeta = HistoricalObservationSportSignalsReadPort(
                HistoricalObservationRepository(isolated), SportSignalDeviceSelection.Single(betaId),
            ).read(SportRecognitionSignalsRequest(base - dayMs, base + 2_000L))
            assertTrue(signalsBeta.heartRate.isNotEmpty() && signalsBeta.speed.isNotEmpty() && signalsBeta.steps.isEmpty())

            val metadataEvents = CopyOnWriteArrayList<WearableEvent>()
            val betaMetaSession = WearableAdapters.openCanonicalSession(
                isolated, WearableIdentity(betaId), null, registry,
            ) as CanonicalWearableSession
            betaMetaSession.refreshMetadata(WearableEventListener { metadataEvents += it })
            val metaFailure = metadataEvents.filterIsInstance<WearableEvent.Failed>().single()
            assertEquals(WearableFailureKind.UNAVAILABLE, metaFailure.failure.kind)
            assertTrue(metaFailure.failure.safeMessage.contains("DEVICE_METADATA"))
            betaMetaSession.close()

            // Controlled close ends live acceptance; no further fabricated persistence.
            val beforeClose = countDeviceRows(isolated, alphaId)
            alphaSession.close()
            betaSession.close()
            assertFalse(alphaRaw.emitLive("heart_rate", WearableValue.Integer(75), "bpm", measuredAtMs = base, receivedAtMs = base))
            assertEquals(beforeClose, countDeviceRows(isolated, alphaId))
        } finally {
            try { alphaSessionRef[0]?.close() } catch (_: Exception) { }
            try { betaSessionRef[0]?.close() } catch (_: Exception) { }
            MeasurementDeviceSelectionStore.clear(isolated)
            cleanupDevices(isolated, cleanup)
            isolated.clearPrefs()
            root.deleteRecursively()
        }
    }

    @Test
    fun alphaBetaDataProvenanceAndConfigBackupRestoreParityInFreshIsolatedInstances() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val sourceRoot = Files.createTempDirectory(baseContext.cacheDir.toPath(), "q5-e2e-src-").toFile()
        val targetRoot = Files.createTempDirectory(baseContext.cacheDir.toPath(), "q5-e2e-tgt-").toFile()
        val suffix = System.nanoTime().toString()
        val source = IsolatedContext(baseContext, sourceRoot, "q5s-$suffix")
        val target = IsolatedContext(baseContext, targetRoot, "q5t-$suffix")
        val alphaId = "e2e-br-alpha-$suffix"
        val betaId = "e2e-br-beta-$suffix"
        val base = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val now = Instant.ofEpochMilli(base + 2_000L)
        try {
            val clock = VirtualClock(base)
            val registry = WearableAdapterRegistry(listOf(
                adapter("br-$suffix", clock, listOf(alphaSpec(alphaId, base, zone), betaSpec(betaId, base)))
            ))
            for (id in listOf(alphaId, betaId)) {
                val session = WearableAdapters.openCanonicalSession(source, WearableIdentity(id), null, registry) as CanonicalWearableSession
                val raw = session.underlying as VirtualWearableSession
                val forwarded = CopyOnWriteArrayList<WearableEvent>()
                session.startCollection(WearableCollectionMode.FULL_RECORDING, WearableEventListener { forwarded += it })
                val hrValue = if (id == alphaId) 74 else 90
                raw.emitLive("heart_rate", WearableValue.Integer(hrValue.toLong()), "bpm",
                    measuredAtMs = base - 60_000L, receivedAtMs = base)
                syncAndPump(session, forwarded, raw)
                session.close()
            }
            assertTrue(MeasurementDeviceSelectionStore.select(source, alphaId))
            SpO2DisplaySettings.save(source, SpO2DisplaySettings(96, 91))

            val archive = ByteArrayOutputStream().also { DatabaseBackup.write(source, it) }.toByteArray()
            DatabaseBackup.prepareRestore(target, ByteArrayInputStream(archive)).use { plan ->
                assertEquals(BACKUP_VERSION, plan.version)
                DatabaseBackup.restore(target, plan)
            }
            val query = HistoricalObservationQuery(Instant.ofEpochMilli(base - dayMs), Instant.ofEpochMilli(base + dayMs), limit = 5_000)
            val sourceRows = HistoricalObservationRepository(source).read(query).observations.associateBy {
                listOf(it.deviceId, it.metric, it.measuredAt.toEpochMilli().toString(), it.sampleId).joinToString("|")
            }
            val targetRows = HistoricalObservationRepository(target).read(query).observations.associateBy {
                listOf(it.deviceId, it.metric, it.measuredAt.toEpochMilli().toString(), it.sampleId).joinToString("|")
            }
            assertEquals(sourceRows.keys.filter { it.startsWith(alphaId) || it.startsWith(betaId) }.toSet(),
                targetRows.keys.filter { it.startsWith(alphaId) || it.startsWith(betaId) }.toSet())
            for ((key, expected) in sourceRows) {
                if (!key.startsWith(alphaId) && !key.startsWith(betaId)) continue
                val actual = targetRows.getValue(key)
                assertEquals(expected.value, actual.value, 0.0)
                assertEquals(expected.genericProvenance, actual.genericProvenance)
                assertEquals(expected.source, actual.source)
            }
            // Selection is intentionally non-portable/device-specific; fresh target defaults to CIRQA until explicit selection.
            assertNull(MeasurementDeviceSelectionStore.selectedDeviceId(target))
            assertTrue(MeasurementDeviceSelectionStore.select(target, alphaId))
            val sourceSleep = DatabaseSleepStageReadPort(source, selectionProvider = { CanonicalDeviceSelection.Device(alphaId) })
                .read(SleepStageReadRequest(base - dayMs, base + 2_000L))
            val targetSleep = DatabaseSleepStageReadPort(target, selectionProvider = { CanonicalDeviceSelection.Device(alphaId) })
                .read(SleepStageReadRequest(base - dayMs, base + 2_000L))
            assertEquals(sourceSleep, targetSleep)
            assertTrue(targetSleep.isNotEmpty() && targetSleep.all { it.origin == ProjectionOrigin.GENERIC_IMPORT })
            val sourceTrend = DatabaseTrendCardReadPort(source, selectionProvider = { CanonicalDeviceSelection.Device(alphaId) }).read(
                TrendCardReadRequest(now.minusSeconds(180L * 86_400L), now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant(),
                    now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant(), base - 7 * dayMs, base + 2_000L)
            )
            val targetTrend = DatabaseTrendCardReadPort(target, selectionProvider = { CanonicalDeviceSelection.Device(alphaId) }).read(
                TrendCardReadRequest(now.minusSeconds(180L * 86_400L), now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant(),
                    now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant(), base - 7 * dayMs, base + 2_000L)
            )
            assertEquals(sourceTrend, targetTrend)
            assertEquals(SpO2DisplaySettings.read(source), SpO2DisplaySettings.read(target))
            assertEquals(96, SpO2DisplaySettings.read(target).greenFrom)
            assertEquals(91, SpO2DisplaySettings.read(target).redBelow)
        } finally {
            source.clearPrefs(); target.clearPrefs()
            sourceRoot.deleteRecursively(); targetRoot.deleteRecursively()
        }
    }
}

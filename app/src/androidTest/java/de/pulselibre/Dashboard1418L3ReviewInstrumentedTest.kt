package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.gamification.ChallengesActivity
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent W16K/#1418 review probes. Synthetic isolated data only; no product changes. */
@RunWith(AndroidJUnit4::class)
class Dashboard1418L3ReviewInstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        private val root: File,
        private val prefix: String,
    ) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "${prefix}_${root.name}_$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dash1418-review-$label-").toFile()
        return IsolatedContext(base, root, "dash1418review-${System.nanoTime()}")
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun waitForTag(view: View, tagName: String, timeoutMs: Long = 8_000L): View {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found: View? = null
            instrumentation.runOnMainSync { found = view.findViewWithTag(tagName) }
            if (found != null) return found
            Thread.sleep(20)
        }
        throw AssertionError("view tag '$tagName' not found")
    }

    @Test
    fun restingPulsePeriodDailyValueFollowsExistingMedianRule() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        val day = LocalDate.of(2026, 12, 25)
        val values = listOf(
            Instant.parse("2026-12-25T06:00:00Z") to 50.0,
            Instant.parse("2026-12-25T07:00:00Z") to 60.0,
            Instant.parse("2026-12-25T08:00:00Z") to 100.0,
        )
        val existing = DailyAggregation.group(values, zone, steps = false)
        val newPeriod = DashboardDailyValues.summarize(
            values, DashboardMeasurement.RESTING_PULSE, zone, day, day.plusDays(1),
        )
        assertEquals(existing[day], newPeriod[day])
    }

    @Test
    fun dailyStepsWithMidDayResetStayConsistentWithExistingCounterRule() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        val day = LocalDate.of(2026, 12, 25)
        val values = listOf(
            Instant.parse("2026-12-25T07:00:00Z") to 8000.0,
            Instant.parse("2026-12-25T11:00:00Z") to 200.0,
            Instant.parse("2026-12-25T12:00:00Z") to 500.0,
        )
        val existing = DailyAggregation.group(values, zone, steps = true)
        val newPeriod = DashboardDailyValues.summarize(
            values, DashboardMeasurement.STEPS, zone, day, day.plusDays(1),
        )
        assertEquals(existing[day], newPeriod[day])
    }

    @Test
    fun selectedDeviceStatValuesDoNotComeFromUnrelatedR1Events() {
        val ctx = isolated("device-source-stat")
        val now = Instant.now()
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, "band-A"))
            CirqaDatabase(ctx).use { db ->
                val stamp = now.minusSeconds(120)
                val line = """{"schema":1,"type":"reading","received_at_utc":"$stamp","service":6,"bpm":90}"""
                assertTrue(db.insertLine(line))
            }
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                val metric = DashboardMetric(
                    "Herzfrequenz", "65 bpm", "Quelle: FIT · Gerät: band-A · Qualität: UNATTESTED", now,
                )
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view)
                    activity.setContentView(frame)
                    view.render(listOf(metric))
                }
                waitForTag(view, "tile_today_stats_Herzfrequenz")
                val all = descendants(view).flatMap { v ->
                    listOfNotNull((v as? TextView)?.text?.toString(), v.contentDescription?.toString())
                }.joinToString(" | ")
                // T90 is an unrelated night-oxygen label and contains "90"; the probe must assert the
                // unrelated heart-rate measurement value (90 bpm), not an arbitrary substring.
                assertFalse(
                    "selected canonical-device metric (65 bpm) must not display stats computed from another R1 event (90 bpm): $all",
                    all.contains("90 bpm"),
                )
            }
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }

    @Test
    fun unvalidatedQualityIndicatorRemainsVisibleWithSourcesOptionDisabled() {
        val ctx = isolated("quality-hint")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val note = "Quelle: IMPORT · Gerät: synthetic · Qualität: UNATTESTED"
        try {
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view)
                    activity.setContentView(frame)
                    view.render(listOf(DashboardMetric("Stress (Geräteskala)", "34 / 100", note, Instant.now())))
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val all = descendants(view).flatMap { v ->
                    listOfNotNull((v as? TextView)?.text?.toString(), v.contentDescription?.toString())
                }.joinToString(" | ")
                val expectedSuffix = ctx.getString(R.string.uv_suffix).trim()
                assertTrue("mandatory unvalidated marker must remain visible with SOURCES hidden; expected '$expectedSuffix' in: $all",
                    all.contains(expectedSuffix))
                assertFalse("optional SOURCES line must not be shown when disabled", all.contains("Qualität: UNATTESTED"))
            }
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }

    @Test
    fun periodReaderKeepsLiveAndFitSameInstantValueWithoutSharedIdentityAndReactsToLaterImport() {
        val ctx = isolated("period-reader")
        val zone = ZoneId.of("Europe/Berlin")
        val day = LocalDate.of(2026, 12, 25)
        val today = day.plusDays(1)
        val now = today.atTime(12, 0).atZone(zone).toInstant()
        val t = day.atTime(10, 0).atZone(zone).toInstant()
        var fitRows = emptyList<ProjectionPoint>()
        val fitPort = object : FitHistoryReadPort {
            override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot =
                FitHistoryWindowSnapshot(fitRows, true, false, null, emptyMap(), 0)
            override fun latest(request: FitHistoryLatestRequest): Instant? = null
        }
        val dailyPort = DailyValueReadPort { _, _, _ -> listOf(t to 70.0) }
        val reader = DashboardPeriodReader(ctx, dailyPort) { FitHistoryReader(fitPort) }
        try {
            assertEquals(70.0, reader.read(DashboardMeasurement.PULSE, zone, today, 2, now)[day]!!, 0.0)
            // Later FIT import delivers equal time/value plus a distinct later reading; without shared identity
            // all three records remain (70, 70, 80 -> 73.333), not silently collapsed to two.
            fitRows = listOf(
                ProjectionPoint(t.toEpochMilli(), 70.0, "bpm"),
                ProjectionPoint(t.plusSeconds(600).toEpochMilli(), 80.0, "bpm"),
            )
            assertEquals((70.0 + 70.0 + 80.0) / 3.0, reader.read(DashboardMeasurement.PULSE, zone, today, 2, now)[day]!!, 1e-9)
        } finally {
            ctx.cleanup()
        }
    }

    @Test
    fun periodReaderKeepsEqualLiveAndFitValuesWithoutSharedIdentity() {
        val ctx = isolated("period-reader-clock")
        val zone = ZoneId.of("Europe/Berlin")
        val day = LocalDate.of(2026, 12, 25)
        val today = day.plusDays(1)
        val now = today.atTime(12, 0).atZone(zone).toInstant()
        val liveAt = day.atTime(10, 0).atZone(zone).toInstant()
        val fitAt = liveAt.plusSeconds(180) // distinct timestamps, no shared live/FIT sample or device identity
        val fitPort = object : FitHistoryReadPort {
            override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot =
                FitHistoryWindowSnapshot(listOf(ProjectionPoint(fitAt.toEpochMilli(), 70.0, "bpm")), true, false, null, emptyMap(), 0)
            override fun latest(request: FitHistoryLatestRequest): Instant? = null
        }
        val dailyPort = DailyValueReadPort { _, _, _ ->
            listOf(liveAt to 70.0, liveAt.plusSeconds(600) to 80.0)
        }
        try {
            val value = DashboardPeriodReader(ctx, dailyPort) { FitHistoryReader(fitPort) }
                .read(DashboardMeasurement.PULSE, zone, today, 2, now)[day]
            // N8: equal value at a different time is NOT a provable duplicate; both real readings remain.
            assertEquals("distinct live/FIT readings must remain", (70.0 + 80.0 + 70.0) / 3.0, value!!, 1e-9)
        } finally {
            ctx.cleanup()
        }
    }

    @Test
    fun legacyConfigSurvivesMigrationBackupRestoreAndSimulatedRestartWithMultipleTiles() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dash1418-review-legacy-").toFile()
        val prefix = "dash1418review-legacy-${System.nanoTime()}"
        val first = IsolatedContext(base, root, prefix)
        val prefs = first.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        val rawConfig = listOf(
            "Herzfrequenz\u001eweek_avg,today_min",
            "Schritte (Tageszähler)\u001egoal,week_min",
            "Atemfrequenz\u001emonth_avg,trend,scale",
            "kaputt\u001e",
        ).joinToString("\u001f")
        val legacyLayout = DashboardLayout.encode(listOf(
            DashboardLayout.Entry("Atemfrequenz", favorite = true, visible = true),
            DashboardLayout.Entry("Herzfrequenz", visible = false),
            DashboardLayout.Entry("Schritte (Tageszähler)", visible = true, favorite = false),
        ))
        prefs.edit()
            .putString(DashboardTilePreferences.LAYOUT_KEY, legacyLayout)
            .putString(DashboardTilePreferences.CONFIG_KEY, rawConfig)
            .commit()
        val keys = DashboardTileCatalog.defaultKeys(dashboardOverview(listOf(
            DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test"),
            DashboardMetric("Atemfrequenz", "15 /min", "Quelle: Test"),
            DashboardMetric("Schritte (Tageszähler)", "120", "Quelle: Test"),
            DashboardMetric("Schrittziel", "10000", ""),
        )))
        try {
            val expectedConfig = mapOf(
                DashboardTileCatalog.HEART to setOf(DashboardTileFeature.WEEK_AVG, DashboardTileFeature.TODAY_MIN),
                DashboardTileCatalog.STEPS to setOf(DashboardTileFeature.GOAL, DashboardTileFeature.WEEK_MIN),
                DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION) to setOf(
                    DashboardTileFeature.MONTH_AVG, DashboardTileFeature.TREND, DashboardTileFeature.SCALE,
                ),
            )
            val expectedLayout = DashboardTilePreferences.readLayout(first, keys)
            assertEquals(expectedConfig, DashboardTilePreferences.readConfigs(first))
            assertTrue(expectedLayout.any { it.key == DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION) && it.favorite })
            assertFalse(expectedLayout.single { it.key == DashboardTileCatalog.HEART }.visible)

            val exported = ArrayList<String>()
            AppSettingsBackup.export(first) { exported += it }
            val relevant = exported.filter {
                org.json.JSONObject(it).optString("store") == DashboardTilePreferences.STORE
            }
            assertTrue(relevant.any { org.json.JSONObject(it).getString("key") == DashboardTilePreferences.LAYOUT_KEY })
            assertTrue(relevant.any { org.json.JSONObject(it).getString("key") == DashboardTilePreferences.CONFIG_KEY })

            // Wipe and restore through the real allowlisted backup parser/path into a fresh wrapper with the same backing prefs.
            prefs.edit().clear().commit()
            AppSettingsBackup.restore(first, AppSettingsBackup.validateAll(exported.asSequence()))

            // New Context instance simulates process restart: persisted prefs must still yield stable IDs/options.
            val second = IsolatedContext(base, root, prefix)
            assertEquals(expectedConfig, DashboardTilePreferences.readConfigs(second))
            assertEquals(expectedLayout, DashboardTilePreferences.readLayout(second, keys))
            val rendered = DashboardOverviewView(second)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                rendered.render(listOf(
                    DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test"),
                    DashboardMetric("Atemfrequenz", "15 /min", "Quelle: Test"),
                    DashboardMetric("Schritte (Tageszähler)", "120", "Quelle: Test"),
                    DashboardMetric("Schrittziel", "10000", ""),
                ))
            }
            assertNull("hidden legacy tile stays hidden after restart", rendered.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))
            assertNotNull("legacy favourite tile is rendered after restart", rendered.findViewWithTag<View>("dashboard_metric_Atemfrequenz"))
        } finally {
            prefs.edit().clear().commit()
            AppSettingsBackup.STORES.forEach { base.getSharedPreferences("${prefix}_${root.name}_$it", Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    @Test
    fun pulseScaleOptionHasVisibleEffectOnThePulseTile() {
        val ctx = isolated("pulse-scale")
        val base = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            prefs.edit().remove(DashboardTilePreferences.LAYOUT_KEY).commit()
        }
        try {
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                var withScaleGauge = -1
                var withoutScaleGauge = -1
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view, FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                    activity.setContentView(frame)
                    prefs.edit().putString(DashboardTilePreferences.CONFIG_KEY,
                        DashboardTileCatalog.encodeConfigs(mapOf(DashboardTileCatalog.HEART to setOf(DashboardTileFeature.SCALE)))
                    ).commit()
                    view.render(listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test")))
                    withScaleGauge = descendants(view).count { it is HeartRateGaugeView }

                    prefs.edit().putString(DashboardTilePreferences.CONFIG_KEY,
                        DashboardTileCatalog.encodeConfigs(mapOf(DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_AVG)))
                    ).commit()
                    view.render(listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test")))
                    withoutScaleGauge = descendants(view).count { it is HeartRateGaugeView }
                }
                assertTrue("pulse tile must show its gauge/scale when SCALE is enabled", withScaleGauge > 0)
                assertEquals("disabling SCALE on the pulse tile must change the visible tile", 0, withoutScaleGauge)
            }
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }

    @Test
    fun enablingPeriodStatisticAfterDefaultRenderDoesNotUseStaleEmptyStatsCache() {
        val ctx = isolated("period-cache")
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        val now = Instant.now()
        val receivedAt = now.minusSeconds(17)
        val metrics = listOf(DashboardMetric("Herzfrequenz", "66 bpm", "Quelle: Test", receivedAt))
        try {
            // Seed two complete previous local days with synthetic CIRQA pulse readings.
            CirqaDatabase(ctx).use { db ->
                listOf(1L, 2L).forEach { offset ->
                    val stamp = today.minusDays(offset).atTime(12, 0).atZone(zone).toInstant()
                    val line = """{"schema":1,"type":"reading","received_at_utc":"$stamp","service":6,"bpm":64}"""
                    assertTrue(db.insertLine(line))
                }
            }
            prefs.edit().remove(DashboardTilePreferences.LAYOUT_KEY).remove(DashboardTilePreferences.CONFIG_KEY).commit()
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view)
                    activity.setContentView(frame)
                    view.render(metrics)
                }
                // Default configuration has no period option; wait until the first render populated statsCache.
                waitForTag(view, "tile_today_stats_Herzfrequenz")

                prefs.edit().putString(DashboardTilePreferences.CONFIG_KEY,
                    DashboardTileCatalog.encodeConfigs(mapOf(
                        DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG),
                    ))
                ).commit()
                scenario.onActivity { view.render(metrics) }
                val week = waitForTag(view, "tile_week_avg_Herzfrequenz")
                val text = (week as TextView).text.toString()
                assertTrue("expected real 7-day average from seeded historical days, got '$text'",
                    text.contains("64") && !text.contains("Nicht verfügbar"))
            }
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }
}

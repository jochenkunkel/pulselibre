package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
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
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent follow-up probes for #1465 on bbf5d83a; synthetic isolated data only. */
@RunWith(AndroidJUnit4::class)
class ReviewFollowup1465InstrumentedTest {
    private class IsolatedContext(private val base: Context, val root: File, val prefix: String) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "${prefix}_${root.name}_$name"; prefNames += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() { prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }; root.deleteRecursively() }
    }

    private val base: Context get() = ApplicationProvider.getApplicationContext()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun isolated(baseContext: Context = base, label: String = "isolation"): IsolatedContext {
        val root = Files.createTempDirectory(baseContext.cacheDir.toPath(), "review1465-$label-").toFile()
        val ctx = IsolatedContext(baseContext, root, "review1465-${System.nanoTime()}")
        DashboardTileStatisticsCache.clearForTest()
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun sleepMetricValue(view: DashboardOverviewView): String =
        view.findViewWithTag<View>("dashboard_metric_Schlaf")!!
            .findViewWithTag<TextView>("metric_value")!!.text.toString()

    @Test
    fun sleepExistingEmptyExistingCycleRestoresStagesValueAndOpenDayBinding() {
        val ctx = isolated(label = "sleep-cycle")
        val points = AtomicReference<List<ProjectionPoint>>(emptyList())
        val view = DashboardOverviewView(ctx, SleepStageReadPort { points.get() })
        var openDayClicks = 0
        var clickedTitle: String? = null
        view.openDay = { title -> openDayClicks++; clickedTitle = title }
        val now = System.currentTimeMillis()
        fun nightPoints() = listOf(
            ProjectionPoint(now - 3_600_000L, 1.0, "profile_code", origin = ProjectionOrigin.BAND_FIT),
            ProjectionPoint(now - 1_800_000L, 2.0, "profile_code", origin = ProjectionOrigin.BAND_FIT),
        )
        fun renderAndAwait(expectedEmpty: Boolean) {
            instrumentation.runOnMainSync { view.render(emptyList()) }
            val deadline = System.currentTimeMillis() + 8_000L
            var ready = false
            while (System.currentTimeMillis() < deadline) {
                val nights = SleepCardCache.snapshot().nights?.first
                if (nights != null && nights.isEmpty() == expectedEmpty) { ready = true; break }
                Thread.sleep(30)
            }
            assertTrue("sleep cache empty=$expectedEmpty not published", ready)
            instrumentation.runOnMainSync { view.render(emptyList()) }
        }
        try {
            SleepCardCache.invalidate()
            renderAndAwait(expectedEmpty = true)
            val emptyValue = sleepMetricValue(view)

            points.set(nightPoints())
            SleepCardCache.invalidate()
            renderAndAwait(expectedEmpty = false)
            val nonEmptyValue = sleepMetricValue(view)
            assertNotEquals("non-empty stages must change headline value", emptyValue, nonEmptyValue)
            assertNotNull("non-empty stages title missing", view.findViewWithTag<View>("sleep_origin_title"))
            assertTrue("stages box must be visible", view.findViewWithTag<View>("sleep_band_stages")?.visibility == View.VISIBLE)

            points.set(emptyList())
            SleepCardCache.invalidate()
            renderAndAwait(expectedEmpty = true)
            assertEquals("empty cycle must restore baseline metric value", emptyValue, sleepMetricValue(view))
            assertTrue("stages box must hide on empty", view.findViewWithTag<View>("sleep_band_stages")?.visibility != View.VISIBLE)
            instrumentation.runOnMainSync {
                assertTrue(view.findViewWithTag<View>("dashboard_metric_Schlaf")!!.performClick())
            }
            assertEquals("empty sleep tile must fall back to openDay listener", 1, openDayClicks)
            assertEquals("Schlaf", clickedTitle)

            points.set(nightPoints())
            SleepCardCache.invalidate()
            renderAndAwait(expectedEmpty = false)
            assertEquals("returning sleep data must restore stages headline", nonEmptyValue, sleepMetricValue(view))
            assertNotNull("returning sleep stages title missing", view.findViewWithTag<View>("sleep_origin_title"))

            points.set(emptyList())
            SleepCardCache.invalidate()
            renderAndAwait(expectedEmpty = true)
            assertEquals(emptyValue, sleepMetricValue(view))
            instrumentation.runOnMainSync { view.findViewWithTag<View>("dashboard_metric_Schlaf")!!.performClick() }
            assertEquals("second empty cycle must restore openDay again", 2, openDayClicks)
        } finally {
            SleepCardCache.invalidate(); DashboardTileStatisticsCache.clearForTest(); ctx.cleanup()
        }
    }

    @Test
    fun sameNightsWithChangedAssessmentAndNightStatsRefreshReusedSleepTile() {
        val ctx = isolated(label = "sleep-same-nights")
        val t0 = System.currentTimeMillis() - 8L * 3_600_000L
        val night = SleepStages.Night(listOf(
            SleepStages.Event(t0, 1, ProjectionOrigin.BAND_FIT),
            SleepStages.Event(t0 + 1_800_000L, 2, ProjectionOrigin.BAND_FIT),
            SleepStages.Event(t0 + 3_600_000L, 3, ProjectionOrigin.BAND_FIT),
        ))
        val nights = listOf(night)
        fun assessment(score: Int) = BandSleepAssessment.Night(
            startMs = t0, endMs = t0 + 3_600_000L, score = score, quality = 80, durationScore = 80,
            deepScore = 70, lightScore = 80, remScore = 75, awakeScore = 80, awakenings = 4,
            avgStress = 18.0, restlessMoments = 2,
        )
        val stats51 = NightStatsCore.Stats(51.0, null, null, null, null, null, null)
        val stats62 = stats51.copy(avgHeartRate = 62.0)
        val view = DashboardOverviewView(ctx, SleepStageReadPort { emptyList() })
        try {
            SleepCardCache.invalidate()
            assertEquals(true, SleepCardCache.publish(
                SleepCardCache.snapshot().version, nights to System.currentTimeMillis(), listOf(assessment(77)), mapOf(t0 to stats51),
            ))
            instrumentation.runOnMainSync { view.render(emptyList()) }
            assertTrue(view.findViewWithTag<TextView>("sleep_score")?.text?.toString()?.contains("77") == true)
            assertTrue(view.findViewWithTag<TextView>("night_hr")?.text?.toString()?.contains("51") == true)

            assertEquals(true, SleepCardCache.publish(
                SleepCardCache.snapshot().version, nights to System.currentTimeMillis(), listOf(assessment(88)), mapOf(t0 to stats62),
            ))
            instrumentation.runOnMainSync { view.render(emptyList()) }
            assertTrue("same nights with new assessment must refresh", view.findViewWithTag<TextView>("sleep_score")?.text?.toString()?.contains("88") == true)
            assertTrue("same nights with new night stats must refresh", view.findViewWithTag<TextView>("night_hr")?.text?.toString()?.contains("62") == true)
        } finally {
            SleepCardCache.invalidate(); DashboardTileStatisticsCache.clearForTest(); ctx.cleanup()
        }
    }

    @Test
    fun widthOrientationFontThemeAndLocaleChangesRebuildSpecialTiles() {
        val initial = Configuration(base.resources.configuration).apply {
            setLocale(Locale.GERMAN); fontScale = 1f; screenWidthDp = 400; screenHeightDp = 800
            orientation = Configuration.ORIENTATION_PORTRAIT
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
        }
        val configured = AppLanguageSettings.wrap(base).createConfigurationContext(initial)
        val ctx = IsolatedContext(configured, Files.createTempDirectory(base.cacheDir.toPath(), "review1465-config-").toFile(), "review1465-config-${System.nanoTime()}")
        val view = DashboardOverviewView(ctx)
        try {
            fun renderSpecial(): Pair<View, View> {
                var night: View? = null
                var hrv: View? = null
                instrumentation.runOnMainSync {
                    view.render(emptyList())
                    night = view.findViewWithTag("dashboard_night_oxygen_insights")
                    hrv = view.findViewWithTag("dashboard_hrv")
                }
                assertNotNull("night tile missing", night)
                assertNotNull("HRV tile missing", hrv)
                return requireNotNull(night) to requireNotNull(hrv)
            }
            fun mutate(transform: (Configuration) -> Unit, label: String, previous: Pair<View, View>): Pair<View, View> {
                val next = Configuration(configured.resources.configuration).also(transform)
                @Suppress("DEPRECATION")
                instrumentation.runOnMainSync {
                    configured.resources.updateConfiguration(next, configured.resources.displayMetrics)
                }
                val updated = renderSpecial()
                assertNotSame("$label must rebuild night tile", previous.first, updated.first)
                assertNotSame("$label must rebuild HRV tile", previous.second, updated.second)
                return updated
            }
            var current = renderSpecial()
            current = mutate({ c -> c.orientation = Configuration.ORIENTATION_LANDSCAPE; c.screenWidthDp = 800; c.screenHeightDp = 400 }, "orientation/width", current)
            current = mutate({ c -> c.fontScale = 1.6f }, "fontScale", current)
            current = mutate({ c -> c.uiMode = (c.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES }, "dark theme", current)
            mutate({ c -> c.setLocale(Locale.FRENCH) }, "locale", current)
        } finally {
            SleepCardCache.invalidate(); DashboardTileStatisticsCache.clearForTest(); ctx.cleanup()
        }
    }

    @Test
    fun reusedCardBindsOpenDayChangesAndRestoresAfterDetach() {
        val ctx = isolated(label = "open-day")
        val port = DashboardTileBatchReadPort { items, _, _, _ ->
            items.map { DashboardTileBatchResult(it.key, DashboardTileStatistics(it.descriptor.id, it.descriptor.kind)) }
        }
        val view = DashboardOverviewView(ctx)
        view.tileBatchReadPort = port
        val metrics = listOf(
            DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test", Instant.now()),
            DashboardMetric("Atemfrequenz", "15 /min", "Quelle: Test", Instant.now()),
        )
        try {
            instrumentation.runOnMainSync { view.render(metrics) }
            val before = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")!!
            var clicks = 0
            var title: String? = null
            view.openDay = { clicked -> clicks++; title = clicked }
            instrumentation.runOnMainSync {
                view.render(metrics)
                view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")!!.performClick()
            }
            val reused = view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")!!
            assertSame("unchanged card must be reused", before, reused)
            assertEquals("reused card must bind new openDay", 1, clicks)
            assertEquals("Herzfrequenz", title)
            view.openDay = null
            instrumentation.runOnMainSync {
                view.render(metrics)
                view.findViewWithTag<View>("dashboard_metric_Herzfrequenz")!!.performClick()
            }
            assertEquals("cleared openDay must not keep old listener", 1, clicks)
        } finally {
            DashboardTileStatisticsCache.clearForTest(); ctx.cleanup()
        }
    }

    @Test
    fun detachedWindowTargetIgnoresLateBatchResult() {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val port = DashboardTileBatchReadPort { items, _, _, _ ->
            started.countDown()
            gate.await(8, TimeUnit.SECONDS)
            val result = items.map {
                DashboardTileBatchResult(it.key, DashboardTileStatistics(it.descriptor.id, it.descriptor.kind, todayAverage = DashboardStatValue.of(77.0)))
            }
            returned.countDown()
            result
        }
        val viewRef = AtomicReference<DashboardOverviewView?>()
        val frameRef = AtomicReference<FrameLayout?>()
        val boxRef = AtomicReference<ViewGroup?>()
        var isolatedCtx: IsolatedContext? = null
        ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    val ctx = IsolatedContext(activity, Files.createTempDirectory(activity.cacheDir.toPath(), "review1465-detach-").toFile(), "review1465-detach-${System.nanoTime()}")
                    isolatedCtx = ctx
                    val view = DashboardOverviewView(ctx)
                    val frame = FrameLayout(activity)
                    frame.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    activity.setContentView(frame)
                    view.tileBatchReadPort = port
                    viewRef.set(view)
                    frameRef.set(frame)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    viewRef.get()!!.render(listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test", Instant.now())))
                    val target = viewRef.get()!!.findViewWithTag<View>("tile_insights_Herzfrequenz")
                    assertTrue("target box missing", target is ViewGroup)
                    boxRef.set(target as ViewGroup)
                }
                assertTrue("batch read did not start", started.await(5, TimeUnit.SECONDS))
                val box = boxRef.get()!!
                val visibilityBefore = box.visibility
                val childCountBefore = box.childCount
                scenario.onActivity { activity ->
                    val view = viewRef.get()!!
                    assertTrue("test view must be attached before detach", view.isAttachedToWindow)
                    frameRef.get()!!.removeView(view)
                    activity.setContentView(TextView(activity))
                }
                instrumentation.waitForIdleSync()
                gate.countDown()
                assertTrue("batch read did not return", returned.await(5, TimeUnit.SECONDS))
                instrumentation.waitForIdleSync()
                Thread.sleep(200)
                instrumentation.runOnMainSync {
                    assertFalse("test view must be detached", viewRef.get()!!.isAttachedToWindow)
                    assertEquals("detached window must not receive late batch visibility", visibilityBefore, box.visibility)
                    assertEquals("detached window must not rewrite tile children", childCountBefore, box.childCount)
                }
            } finally {
                gate.countDown()
                isolatedCtx?.cleanup()
                DashboardTileStatisticsCache.clearForTest()
            }
        }
    }

    @Test
    fun deviceSwitchAndGenerationInvalidationRefreshSpecialTiles() {
        val ctx = isolated(label = "device-generation")
        val view = DashboardOverviewView(ctx)
        try {
            MeasurementDeviceSelectionStore.clear(ctx)
            instrumentation.runOnMainSync { view.render(emptyList()) }
            val nightBefore = view.findViewWithTag<View>("dashboard_night_oxygen_insights")!!
            val hrvBefore = view.findViewWithTag<View>("dashboard_hrv")!!
            val sleepVersion = SleepCardCache.snapshot().version
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, "review-band-b"))
            assertTrue("device switch must invalidate sleep cache", SleepCardCache.snapshot().version > sleepVersion)
            instrumentation.runOnMainSync { view.render(emptyList()) }
            assertNotSame("device switch must rebuild night tile", nightBefore, view.findViewWithTag<View>("dashboard_night_oxygen_insights"))
            assertNotSame("device switch must rebuild HRV tile", hrvBefore, view.findViewWithTag<View>("dashboard_hrv"))

            view.clearNightCacheForTest()
            view.seedNightCacheForTest(NocturnalOxygen.Summary(true, "ok", 123, 95.0, 1.0, 0.0, 0.0))
            instrumentation.runOnMainSync { view.render(emptyList()) }
            assertNotNull("seeded night hours cell missing", view.findViewWithTag<View>("indicator_night_hours"))
            assertTrue(descendants(view).filterIsInstance<TextView>().any { it.text.toString() == "123" })
            instrumentation.runOnMainSync {
                DashboardTileStatisticsCache.invalidate()
                view.render(emptyList())
                assertNull("stale generation night hours cell must disappear", view.findViewWithTag<View>("indicator_night_hours"))
                assertNotNull("generation invalidation must show loading state", view.findViewWithTag<View>("indicator_night_loading"))
            }
        } finally {
            view.clearNightCacheForTest()
            MeasurementDeviceSelectionStore.clear(ctx)
            SleepCardCache.invalidate(); DashboardTileStatisticsCache.clearForTest(); ctx.cleanup()
        }
    }
}

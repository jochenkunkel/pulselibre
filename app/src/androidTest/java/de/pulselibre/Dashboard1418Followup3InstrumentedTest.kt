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
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Product regressions for the third #1418 follow-up (N8/N9/N10/N11/N12). Synthetic isolated data only. */
@RunWith(AndroidJUnit4::class)
class Dashboard1418Followup3InstrumentedTest {
    private class IsolatedContext(
        private val base: Context,
        val root: File,
        val prefix: String,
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

    private val raw = ApplicationProvider.getApplicationContext<Context>()
    private val berlin: ZoneId = ZoneId.of("Europe/Berlin")

    private fun isolated(label: String, config: Configuration? = null): IsolatedContext {
        val base = if (config != null) raw.createConfigurationContext(config) else raw
        val root = Files.createTempDirectory(raw.cacheDir.toPath(), "dash1418-f3-$label-").toFile()
        val ctx = IsolatedContext(base, root, "dash1418f3-${System.nanoTime()}")
        DashboardTileStatisticsCache.clearForTest()
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun allText(view: View): String = descendants(view).flatMap { v ->
        listOfNotNull((v as? TextView)?.text?.toString(), v.contentDescription?.toString())
    }.joinToString(" | ")

    private fun waitForTag(view: View, tagName: String, timeoutMs: Long = 10_000L): View {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found: View? = null
            instrumentation.runOnMainSync { found = view.findViewWithTag(tagName) }
            if (found != null) return found
            Thread.sleep(30)
        }
        throw AssertionError("view tag '$tagName' not found; text=${allText(view)}")
    }

    private fun line(service: Int, key: String, value: Long, at: Instant): String =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$key":$value}"""

    @Test
    fun optionalUnavailableRowsShowTheirFeatureLabelInsteadOfBareUnavailable() {
        val ctx = isolated("optional-labels")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            assertTrue(DashboardTilePreferences.saveConfigs(ctx, mapOf(
                DashboardTileCatalog.HEART to setOf(DashboardTileFeature.BAND_HISTORY),
                DashboardTileCatalog.SPO2 to setOf(DashboardTileFeature.SPO2_BANDS),
                DashboardTileCatalog.idFor(DashboardMeasurement.CALORIES_ACTIVE) to setOf(DashboardTileFeature.BAND_DAY_TOTAL),
            )))
            val metrics = listOf(
                DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: synthetisch", Instant.now()),
                DashboardMetric("Sauerstoffsättigung · SpO₂", "97 %", "Quelle: synthetisch", Instant.now()),
                DashboardMetric("Kalorien aktiv (Gerätewert)", "640 kcal", "Quelle: synthetisch", Instant.now()),
            )
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                    activity.setContentView(frame)
                    view.render(metrics)
                }
                waitForTag(view, "tile_fit_Herzfrequenz")
                waitForTag(view, "tile_spo2_bands_Sauerstoffsättigung · SpO₂")
                waitForTag(view, "tile_band_day_Kalorien aktiv (Gerätewert)")
                Thread.sleep(250)
                val text = allText(view)
                for (feature in listOf(
                    DashboardTileFeature.BAND_HISTORY,
                    DashboardTileFeature.SPO2_BANDS,
                    DashboardTileFeature.BAND_DAY_TOTAL,
                )) {
                    val expected = ctx.getString(
                        R.string.dash_optional_unavailable,
                        DashboardTileCatalog.featureLabel(ctx, feature),
                        ctx.getString(R.string.dash_unavailable),
                    )
                    assertTrue("configured option without data must be labelled: expected '$expected' in $text", text.contains(expected))
                }
            }
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun trendAndPreviousPeriodWithLongUnitKeepReservedHeightInFourLocales() {
        val keys = listOf(
            DashboardTileCatalog.HEART,
            DashboardTileCatalog.SPO2,
            DashboardTileCatalog.SLEEP,
            DashboardTileCatalog.NIGHT,
            DashboardTileCatalog.HRV,
            DashboardTileCatalog.STEPS,
            DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION),
        )
        val layout = keys.map { key ->
            DashboardLayout.Entry(
                key,
                visible = key == DashboardTileCatalog.HEART || key == DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION),
                favorite = true,
            )
        }
        for (tag in listOf("de", "en", "es", "fr")) {
            val configuration = Configuration(raw.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(tag))
                fontScale = 1f
                screenWidthDp = 360
            }
            val ctx = isolated("height-$tag", configuration)
            val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            val zone = ZoneId.systemDefault()
            val now = Instant.now()
            val today = now.atZone(zone).toLocalDate()
            val dayStart = today.atStartOfDay(zone).toInstant()
            val elapsed = (now.toEpochMilli() - dayStart.toEpochMilli()).coerceAtLeast(3_600_000L)
            fun todayAt(f: Double) = Instant.ofEpochMilli(dayStart.toEpochMilli() + (elapsed * f).toLong())
            try {
                prefs.edit().putString(
                    DashboardTilePreferences.CONFIG_KEY,
                    DashboardTileCatalog.encodeConfigs(mapOf(
                        DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_AVG),
                        DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION) to setOf(
                            DashboardTileFeature.TODAY_AVG,
                            DashboardTileFeature.PREVIOUS_PERIOD,
                            DashboardTileFeature.TREND,
                        ),
                    )),
                ).putString(DashboardTilePreferences.LAYOUT_KEY, DashboardLayout.encode(layout)).commit()
                CirqaDatabase(ctx).use { db ->
                    assertTrue(db.insertLine(line(6, "bpm", 70L, todayAt(0.2))))
                    assertTrue(db.insertLine(line(6, "bpm", 72L, todayAt(0.8))))
                    assertTrue(db.insertLine(line(21, "breaths_per_min", 15L, todayAt(0.2))))
                    assertTrue(db.insertLine(line(21, "breaths_per_min", 16L, todayAt(0.8))))
                    assertTrue(db.insertLine(line(21, "breaths_per_min", 14L,
                        today.minusDays(1).atTime(10, 0).atZone(zone).toInstant())))
                    assertTrue(db.insertLine(line(21, "breaths_per_min", 10L,
                        today.minusDays(8).atTime(10, 0).atZone(zone).toInstant())))
                }
                val inner = DatabaseDashboardTileBatchReadPort(ctx)
                val computed = CountDownLatch(1)
                val release = CountDownLatch(1)
                val port = DashboardTileBatchReadPort { items, nowIn, zoneIn, goal ->
                    val result = inner.read(items, nowIn, zoneIn, goal)
                    computed.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    result
                }
                val metrics = listOf(
                    DashboardMetric("Herzfrequenz", "72 bpm", "Quelle: synthetisch", now),
                    DashboardMetric("Atemfrequenz", "16 / min", "Quelle: synthetisch", now),
                )
                try {
                    ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                        val view = DashboardOverviewView(ctx)
                        view.tileBatchReadPort = port
                        scenario.onActivity { activity ->
                            val frame = FrameLayout(activity)
                            frame.addView(view, FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                            ))
                            activity.setContentView(frame)
                            view.render(metrics)
                        }
                        assertTrue("[$tag] batch should compute real results", computed.await(8, TimeUnit.SECONDS))
                        val density = ctx.resources.displayMetrics.density
                        val widthPx = (360 * density + 0.5f).toInt()
                        fun measureBox(): Int {
                            var height = 0
                            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                                view.measure(
                                    View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                                )
                                view.layout(0, 0, widthPx, view.measuredHeight.coerceAtLeast(1))
                                height = view.findViewWithTag<View>("tile_insights_Atemfrequenz")?.height ?: 0
                            }
                            return height
                        }
                        val before = measureBox()
                        release.countDown()
                        val trend = waitForTag(view, "tile_trend_Atemfrequenz") as TextView
                        val previous = waitForTag(view, "tile_previous_period_Atemfrequenz") as TextView
                        Thread.sleep(300)
                        val after = measureBox()
                        assertTrue("[$tag] populated previous-period value must render: ${previous.text}", previous.text.isNotBlank())
                        assertTrue("[$tag] populated trend value must render: ${trend.text}", trend.text.isNotBlank())
                        assertEquals("[$tag] populated trend/previous-period label must not grow reserved height", before, after)
                    }
                } finally {
                    release.countDown()
                }
            } finally {
                prefs.edit().clear().commit()
                DashboardTileStatisticsCache.clearForTest()
                ctx.cleanup()
            }
        }
    }
}

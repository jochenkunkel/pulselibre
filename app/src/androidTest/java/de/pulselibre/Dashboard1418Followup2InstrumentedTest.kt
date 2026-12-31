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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Product regressions for the second #1418 follow-up (B6/B7/N1/N4/N5). Synthetic isolated data only. */
@RunWith(AndroidJUnit4::class)
class Dashboard1418Followup2InstrumentedTest {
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

    private val base: Context get() = ApplicationProvider.getApplicationContext()
    private val berlin: ZoneId = ZoneId.of("Europe/Berlin")

    private fun isolated(label: String): IsolatedContext {
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dash1418-f2-$label-").toFile()
        val ctx = IsolatedContext(base, root, "dash1418f2-${System.nanoTime()}")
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

    private fun commitFitHeartRate(ctx: IsolatedContext, sha: String, day: LocalDate, zone: ZoneId, samples: Int = 12) {
        val observations = ArrayList<FitHistoricalObservations.Observation>()
        repeat(samples) { i ->
            val at = day.atStartOfDay(zone).plusHours(18).plusMinutes(i * 5L).toInstant().toEpochMilli()
            observations += FitHistoricalObservations.Observation(
                metric = FitHistoricalObservations.Metric.HEART_RATE,
                timestampEpochMillis = at,
                value = 60.0 + (i % 12),
                unit = "bpm",
                sourceFileSha256 = sha,
                recordOrdinal = i + 1,
                globalMessageNumber = 55,
                fieldNumber = 27,
                quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                idempotencyKey = "$sha-${i + 1}",
                duplicateFingerprint = "$sha-fp-${i + 1}",
            )
        }
        CirqaDatabase(ctx).use { db ->
            db.ensureHistoricalStoreCopied()
            val written = db.commitFitFile(
                sourceSha256 = sha,
                fileBytes = 4096,
                relativePath = "verified_fit/$sha.fit",
                validatedAtEpochMillis = Instant.now().toEpochMilli(),
                decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = observations,
                deviceMetadata = emptyList(),
                reviewCandidates = emptyList(),
                decodedFields = listOf(FitHistoricalObservations.DecodedField(
                    sourceFileSha256 = sha,
                    recordOrdinal = 1,
                    globalMessageNumber = 0,
                    fieldNumber = 0,
                    fieldKind = "STANDARD",
                    baseTypeCode = 0,
                    fieldSize = 1,
                    developerDataIndex = null,
                    bigEndian = false,
                    rawBytes = byteArrayOf(32),
                    timestampEpochMillis = null,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN,
                )),
            )
            assertTrue("synthetic FIT source must commit observations", written > 0)
        }
    }

    @Test
    fun liveRetentionCompactsEventsAndPeriodStatsUseLiveRollupsWithCacheInvalidation() {
        val ctx = isolated("live-retention")
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = now.atZone(zone).toLocalDate()
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val settings = AggregationPreferences.Settings(
                1,
                de.pulselibre.datenaggregation.AggregationPolicy.defaults().toMutableMap(),
            )
            AggregationPreferences.save(ctx, settings)
            val baseDay = today.minusDays(3)
            val day2 = today.minusDays(2)
            CirqaDatabase(ctx).use { db ->
                for (day in listOf(baseDay, day2)) {
                    for (i in 0 until 6) {
                        val at = day.atTime(12, 0).plusMinutes(i * 5L).atZone(zone).toInstant()
                        assertTrue(db.insertLine(line(6, "bpm", 60L + i, at)))
                    }
                }
            }
            DashboardTileStatisticsCache.clearForTest()
            val genBefore = DashboardTileStatisticsCache.currentGeneration()
            val outcome = AggregationMaintenance.runPostSyncMaintenance(ctx)
            assertFalse("post-sync maintenance failed", outcome.failed)
            val rawOld = CirqaDatabase(ctx).use { db ->
                db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM events WHERE kind='reading' AND service=6 AND dashboard_time < ?",
                    arrayOf(CirqaDatabase.timeKey(today.minusDays(1).atStartOfDay(zone).toInstant())),
                ).use { it.moveToFirst(); it.getLong(0) }
            }
            val liveRollups = CirqaDatabase(ctx).use { db ->
                db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM live_rollups WHERE metric='bpm' AND tier_hours=24",
                    null,
                ).use { it.moveToFirst(); it.getLong(0) }
            }
            val genAfter = DashboardTileStatisticsCache.currentGeneration()
            assertTrue("expected compacted live events, rawOld=$rawOld", rawOld == 0L)
            assertTrue("expected live day rollups, count=$liveRollups", liveRollups >= 2L)
            assertTrue("retention deletion must invalidate stats cache (gen $genBefore -> $genAfter)", genAfter > genBefore)
            val period = DashboardPeriodReader(ctx).read(DashboardMeasurement.PULSE, zone, today, 5, now)
            assertEquals("day2 mean from live rollup 60..65", 62.5, period[day2]!!, 1e-6)
            assertEquals("day3 mean from live rollup 60..65", 62.5, period[today.minusDays(3)]!!, 1e-6)
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun canonicalDeviceModeHidesFitOnlyOptionsInDialogAndRender() {
        val ctx = isolated("canonical-options")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        try {
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, "band-A"))
            // The dialog is shown with the real Activity context in this harness; the selection store reads
            // applicationContext, so mirror the isolated test selection there and clear it again below.
            assertTrue(MeasurementDeviceSelectionStore.select(base, "band-A"))
            assertTrue(DashboardTilePreferences.saveConfigs(ctx, mapOf(
                DashboardTileCatalog.HEART to DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.HEART),
            )))
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                    activity.setContentView(frame)
                    view.render(listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: FIT · Gerät: band-A", Instant.now())))
                }
                waitForTag(view, "tile_today_stats_Herzfrequenz")
                Thread.sleep(150)
                var fitTag: View? = null
                var bandDayTag: View? = null
                instrumentation.runOnMainSync {
                    fitTag = view.findViewWithTag("tile_fit_Herzfrequenz")
                    bandDayTag = view.findViewWithTag("tile_band_day_Herzfrequenz")
                }
                assertNull("canonical device mode must not render hidden BAND_HISTORY as an empty row", fitTag)
                assertNull(bandDayTag)
                scenario.onActivity { activity ->
                    dialog = showDashboardCustomize(
                        activity,
                        listOf(DashboardLayout.Entry(DashboardTileCatalog.HEART)),
                        onSave = {}, onReset = {}, onSaveConfigs = { },
                        initialConfigs = mapOf(DashboardTileCatalog.HEART to DashboardTileCatalog.defaultFeatures(DashboardTileCatalog.HEART)),
                    )
                }
                val decor = requireNotNull(dialog.window).decorView
                scenario.onActivity {
                    decor.findViewWithTag<View>("customize_toggle_${DashboardTileCatalog.HEART}")!!.performClick()
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertNull("BAND_HISTORY must not be offered in canonical device mode",
                        decor.findViewWithTag("customize_feature_${DashboardTileCatalog.HEART}_${DashboardTileFeature.BAND_HISTORY.key}"))
                    assertNotNull("generic options remain offered",
                        decor.findViewWithTag("customize_feature_${DashboardTileCatalog.HEART}_${DashboardTileFeature.TODAY_AVG.key}"))
                    dialog.dismiss()
                }
            }
        } finally {
            MeasurementDeviceSelectionStore.clear(ctx)
            MeasurementDeviceSelectionStore.clear(base)
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun populatedAsyncDynamicTileHeightStaysStableAcrossBatchCompletion() {
        val ctx = isolated("height-stable")
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = now.atZone(zone).toLocalDate()
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            // Seed real live data across multiple hours today and past days for heart rate and SpO2.
            val dayStart = today.atStartOfDay(zone).toInstant()
            val elapsed = (now.toEpochMilli() - dayStart.toEpochMilli()).coerceAtLeast(7_200_000L)
            fun todayAt(fraction: Double) = Instant.ofEpochMilli(dayStart.toEpochMilli() + (elapsed * fraction).toLong())
            CirqaDatabase(ctx).use { db ->
                for ((i, fraction) in listOf(0.15, 0.5, 0.8).withIndex()) {
                    assertTrue(db.insertLine(line(6, "bpm", 70L + i, todayAt(fraction))))
                    assertTrue(db.insertLine(line(19, "spo2_percent", 96L + i / 2, todayAt(fraction))))
                }
                for (daysAgo in 1L..3L) {
                    val at = today.minusDays(daysAgo).atTime(10, 0).atZone(zone).toInstant()
                    assertTrue(db.insertLine(line(6, "bpm", 72L + daysAgo, at)))
                    assertTrue(db.insertLine(line(19, "spo2_percent", 97L, at)))
                }
            }
            commitFitHeartRate(ctx, "b".repeat(64), today.minusDays(1), zone, samples = 12)
            val layout = listOf(
                DashboardLayout.Entry(DashboardTileCatalog.HEART, favorite = true),
                DashboardLayout.Entry(DashboardTileCatalog.SPO2, favorite = true),
                DashboardLayout.Entry(DashboardTileCatalog.SLEEP, visible = false),
                DashboardLayout.Entry(DashboardTileCatalog.NIGHT, visible = false),
                DashboardLayout.Entry(DashboardTileCatalog.HRV, visible = false),
                DashboardLayout.Entry(DashboardTileCatalog.STEPS, visible = false),
            )
            prefs.edit()
                .putString(DashboardTilePreferences.CONFIG_KEY, DashboardTileCatalog.encodeConfigs(mapOf(
                    DashboardTileCatalog.HEART to setOf(
                        DashboardTileFeature.TODAY_MIN, DashboardTileFeature.TODAY_AVG, DashboardTileFeature.TODAY_MAX,
                        DashboardTileFeature.WEEK_AVG, DashboardTileFeature.COVERAGE, DashboardTileFeature.BAND_HISTORY,
                    ),
                    DashboardTileCatalog.SPO2 to setOf(
                        DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG,
                        DashboardTileFeature.BAND_HISTORY, DashboardTileFeature.SPO2_BANDS,
                    ),
                )))
                .commit()
            prefs.edit().putString(DashboardTilePreferences.LAYOUT_KEY, DashboardLayout.encode(layout)).commit()
            val inner = DatabaseDashboardTileBatchReadPort(ctx)
            val computed = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockable = DashboardTileBatchReadPort { items, nowIn, zoneIn, goal ->
                val result = inner.read(items, nowIn, zoneIn, goal)
                computed.countDown()
                release.await(5, TimeUnit.SECONDS)
                result
            }
            val metrics = listOf(
                DashboardMetric("Herzfrequenz", "72 bpm", "Quelle: synthetisch", now),
                DashboardMetric("Sauerstoffsättigung · SpO₂", "97 %", "Quelle: synthetisch", now),
            )
            try {
                ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                    val view = DashboardOverviewView(ctx)
                    view.tileBatchReadPort = blockable
                    scenario.onActivity { activity ->
                        val frame = FrameLayout(activity)
                        frame.addView(view, FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                        ))
                        activity.setContentView(frame)
                        view.render(metrics)
                    }
                    assertTrue("batch should have computed real results", computed.await(8, TimeUnit.SECONDS))
                    val density = ctx.resources.displayMetrics.density
                    val widthPx = (360 * density + 0.5f).toInt()
                    var before = 0
                    var beforeHeart = 0
                    var beforeOxy = 0
                    instrumentation().runOnMainSync {
                        view.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                        )
                        view.layout(0, 0, widthPx, view.measuredHeight.coerceAtLeast(1))
                        before = view.measuredHeight
                        beforeHeart = view.findViewWithTag<View>("tile_insights_Herzfrequenz")?.height ?: 0
                        beforeOxy = view.findViewWithTag<View>("tile_insights_Sauerstoffsättigung · SpO₂")?.height ?: 0
                    }
                    release.countDown()
                    waitForTag(view, "tile_today_stats_Herzfrequenz")
                    Thread.sleep(350)
                    var after = 0
                    var afterHeart = 0
                    var afterOxy = 0
                    instrumentation().runOnMainSync {
                        view.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                        )
                        view.layout(0, 0, widthPx, view.measuredHeight.coerceAtLeast(1))
                        after = view.measuredHeight
                        afterHeart = view.findViewWithTag<View>("tile_insights_Herzfrequenz")?.height ?: 0
                        afterOxy = view.findViewWithTag<View>("tile_insights_Sauerstoffsättigung · SpO₂")?.height ?: 0
                    }
                    assertEquals(
                        "async dynamic rows must not change dashboard height " +
                            "(heart $beforeHeart->$afterHeart, spo2 $beforeOxy->$afterOxy)",
                        before, after,
                    )
                    assertNotNull("populated FIT history row must render", view.findViewWithTag<View>("tile_fit_Herzfrequenz"))
                    assertNotNull("populated SpO2 band row must render", view.findViewWithTag<View>("tile_spo2_bands_Sauerstoffsättigung · SpO₂"))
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

    private fun instrumentation() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun throwingBatchShowsVisibleReadErrorDistinctFromMissingData() {
        val ctx = isolated("failed-batch-error")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val called = CountDownLatch(1)
        val port = DashboardTileBatchReadPort { _, _, _, _ ->
            called.countDown()
            throw IllegalStateException("synthetic read failure")
        }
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
                    view.render(listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: synthetisch", Instant.now())))
                }
                assertTrue("batch did not run", called.await(5, TimeUnit.SECONDS))
                val error = waitForTag(view, "tile_read_error_Herzfrequenz")
                val box = view.findViewWithTag<View>("tile_insights_Herzfrequenz")
                assertNotNull(box)
                assertEquals(View.VISIBLE, box.visibility)
                assertTrue("read error must remain visibly unavailable",
                    allText(view).contains(ctx.getString(R.string.dash_unavailable)))
                val expectedError = ctx.getString(
                    R.string.dash_read_error_arg, ctx.getString(R.string.dash_unavailable),
                )
                assertTrue("read error must be distinguishable from missing data",
                    (error as? TextView)?.text?.toString()?.contains(expectedError) == true ||
                        box.contentDescription?.toString()?.contains(expectedError) == true)
            }
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun singleMeasurementDaysAreReportedInPeriodSuffixAndCoverage() {
        val ctx = isolated("single-day")
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            prefs.edit().putString(DashboardTilePreferences.CONFIG_KEY, DashboardTileCatalog.encodeConfigs(mapOf(
                DashboardTileCatalog.HEART to setOf(
                    DashboardTileFeature.WEEK_AVG, DashboardTileFeature.COVERAGE,
                ),
            ))).commit()
            CirqaDatabase(ctx).use { db ->
                assertTrue(db.insertLine(line(6, "bpm", 66L,
                    today.minusDays(1).atTime(10, 0).atZone(zone).toInstant())))
            }
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                    activity.setContentView(frame)
                    view.render(listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: synthetisch", Instant.now())))
                }
                val week = waitForTag(view, "tile_week_avg_Herzfrequenz") as TextView
                waitForTag(view, "tile_period_single_Herzfrequenz")
                val suffix = ctx.getString(R.string.dash_period_days_suffix_single, 1, 7, 1)
                assertTrue("single-measurement day must not look like a full valid day: ${week.text}", week.text.toString().contains(suffix))
                val single = view.findViewWithTag<TextView>("tile_period_single_Herzfrequenz")!!.text.toString()
                assertTrue("coverage must name single-measurement days: $single", single.contains("7") && single.contains("1"))
            }
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }
}

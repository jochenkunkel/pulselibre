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
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent second-review probes for #1418 on c8d5d4a0; synthetic isolated data, additive tests only. */
@RunWith(AndroidJUnit4::class)
class Dashboard1418Review2InstrumentedTest {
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dash1418-r2-$label-").toFile()
        val ctx = IsolatedContext(base, root, "dash1418r2-${System.nanoTime()}")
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

    private fun waitUntil(timeoutMs: Long = 10_000L, message: String, condition: () -> Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var ok = false
            instrumentation.runOnMainSync { ok = condition() }
            if (ok) return
            Thread.sleep(30)
        }
        throw AssertionError(message)
    }

    private fun line(service: Int, key: String, value: Long, at: Instant): String =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$key":$value}"""

    private fun fitPort(rows: List<ProjectionPoint>, latest: Instant?): FitHistoryReadPort = object : FitHistoryReadPort {
        override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot =
            FitHistoryWindowSnapshot(rows, true, false, latest, emptyMap(), 0)
        override fun latest(request: FitHistoryLatestRequest): Instant? =
            latest?.takeIf { !it.isAfter(request.notAfter) }
    }

    private fun controlledStats(descriptor: DashboardTileDescriptor, value: Double): DashboardTileStatistics =
        DashboardTileStatistics(
            tileId = descriptor.id,
            kind = descriptor.kind,
            current = value,
            todayMin = DashboardStatValue.of(value),
            todayAverage = DashboardStatValue.of(value),
            todayMax = DashboardStatValue.of(value),
            todayCount = 1,
            minutesObserved = 1,
            availableMinutes = 100,
            lastUpdated = Instant.parse("2026-12-29T08:00:00Z"),
            sourcesNote = "Quelle: synthetic",
        )

    @Test
    fun b6PureMergeKeepsDistinctEqualValueMeasurementsWithoutSharedIdentity() {
        val zone = ZoneId.of("Europe/Berlin")
        val day = LocalDate.of(2026, 12, 29)
        val t = day.atTime(10, 0).atZone(zone).toInstant()
        val merged = DashboardPeriodReader.mergeLiveAndFit(
            DashboardMeasurement.PULSE, zone,
            listOf(t to 70.0, t.plusSeconds(600) to 80.0),
            listOf(t.plusSeconds(180) to 70.0),
        )
        assertEquals("equals value + <5 min + unique pair without shared sample/device identity must not drop a real reading",
            3, merged.size)
        val summary = DashboardDailyValues.summarizeDetailed(merged, DashboardMeasurement.PULSE, zone, day, day.plusDays(1))
        assertEquals(3, summary.sampleCounts[day])
        assertEquals(73.3333333333, summary.values[day]!!, 1e-6)
    }

    @Test
    fun b6TodayAndPeriodPathsDropDistinctEqualValueFitMeasurementWithoutSharedIdentity() {
        val ctx = isolated("b6-distinct")
        val zone = ZoneId.of("Europe/Berlin")
        val today = LocalDate.of(2026, 12, 29)
        val now = today.atTime(12, 0).atZone(zone).toInstant()
        val t = today.atTime(10, 0).atZone(zone).toInstant()
        val live70 = t
        val live80 = t.plusSeconds(600)
        val fit70 = t.plusSeconds(180)
        try {
            CirqaDatabase(ctx).use { db ->
                assertTrue(db.insertLine(line(6, "bpm", 70L, live70)))
                assertTrue(db.insertLine(line(6, "bpm", 80L, live80)))
            }
            val port = fitPort(listOf(ProjectionPoint(fit70.toEpochMilli(), 70.0, "bpm")), fit70)
            val insight = TileInsightReader(ctx, fitReaderFactory = { FitHistoryReader(port) })
                .read(DashboardMeasurement.PULSE, zone, now)
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
            val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
            val todayAvg = stats.todayAverage.value
            val todayCount = stats.todayCount

            val period = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> listOf(live70 to 70.0, live80 to 80.0) },
                selectionProvider = { CanonicalDeviceSelection.CirqaDefault },
                fitReaderFactory = { FitHistoryReader(port) },
            ).read(DashboardMeasurement.PULSE, zone, today.plusDays(1), 2, now)[today]
            val expected = (70.0 + 70.0 + 80.0) / 3.0
            assertTrue(
                "distinct live/FIT values must not be collapsed without shared identity: " +
                    "today count=$todayCount avg=$todayAvg (expected count=3 avg=$expected), period avg=$period (expected $expected)",
                todayCount == 3 && todayAvg != null && kotlin.math.abs(todayAvg - expected) < 0.001 &&
                    period != null && kotlin.math.abs(period - expected) < 0.001,
            )
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun n1RawLiveDayAndCoveredFitRollupWithDifferentValuesMustNotSilentlyDropLive() {
        val ctx = isolated("n1-overlap")
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = now.atZone(zone).toLocalDate()
        val day = today.minusDays(2)
        val liveAt = day.atTime(10, 0).atZone(zone).toInstant()
        val fitTime = day.atTime(10, 3).atZone(zone).toInstant()
        val dayStart = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        try {
            CirqaDatabase(ctx).use { db ->
                assertTrue(db.insertLine(line(6, "bpm", 70L, liveAt)))
                ObservationRollups.ensureSchema(db.writableDatabase)
                db.writableDatabase.execSQL(
                    """INSERT OR REPLACE INTO observation_rollups
                       (device_id, metric, unit, tier_hours, bucket_start_ms, bucket_end_ms, value_count, value_sum,
                        value_min, value_max, first_ms, last_ms, last_value, aggregation_version, computed_at_ms)
                       VALUES ('band-X','heart_rate','bpm',24,?,?,?,?,?,?,?,?,?,2,?)""",
                    arrayOf(
                        dayStart.toString(), dayEnd.toString(), "1", "75", "75", "75",
                        fitTime.toEpochMilli().toString(), fitTime.toEpochMilli().toString(), "75",
                        now.toEpochMilli().toString(),
                    ),
                )
                // A FIT raw cutoff covered by the day rollup while the (live) raw event still exists raw.
                db.writableDatabase.execSQL(
                    "INSERT OR REPLACE INTO observation_rollup_state(key, value) VALUES('raw_cutoff_ms', ?)",
                    arrayOf(dayEnd.toString()),
                )
            }
            val value = DashboardPeriodReader(ctx).read(DashboardMeasurement.PULSE, zone, today, 5, now)[day]
            // Different live/FIT values are distinct measurements under the project's own B6 rule; a FIT rollup must
            // not silently erase the raw live measurement of the same day.
            assertEquals(
                "day should combine distinct live 70 and FIT rollup 75 (expected mean 72.5, not silent FIT-only 75)",
                72.5,
                value ?: Double.NaN,
                0.001,
            )
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun n1CompactedRestingPulseMedianUnavailableAndCounterMaxFromLiveRollups() {
        val ctx = isolated("n1-rhr-steps")
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = now.atZone(zone).toLocalDate()
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            AggregationPreferences.save(
                ctx,
                AggregationPreferences.Settings(
                    1,
                    de.pulselibre.datenaggregation.AggregationPolicy.defaults().toMutableMap(),
                ),
            )
            val stepsDay = today.minusDays(3)
            val rhrDay = today.minusDays(2)
            fun stepsLine(steps: Long, at: Instant) =
                """{"schema":1,"type":"reading","received_at_utc":"$at","service":7,"steps":$steps,"goal":10000}"""
            fun rhrLine(resting: Long, at: Instant) =
                """{"schema":1,"type":"reading","received_at_utc":"$at","service":6,"bpm":60,"resting_bpm":$resting}"""
            CirqaDatabase(ctx).use { db ->
                assertTrue(db.insertLine(stepsLine(8000L, stepsDay.atTime(9, 0).atZone(zone).toInstant())))
                assertTrue(db.insertLine(stepsLine(200L, stepsDay.atTime(10, 0).atZone(zone).toInstant())))
                assertTrue(db.insertLine(stepsLine(500L, stepsDay.atTime(11, 0).atZone(zone).toInstant())))
                assertTrue(db.insertLine(rhrLine(50L, rhrDay.atTime(9, 0).atZone(zone).toInstant())))
                assertTrue(db.insertLine(rhrLine(60L, rhrDay.atTime(10, 0).atZone(zone).toInstant())))
                assertTrue(db.insertLine(rhrLine(100L, rhrDay.atTime(11, 0).atZone(zone).toInstant())))
            }
            DashboardTileStatisticsCache.clearForTest()
            val genBefore = DashboardTileStatisticsCache.currentGeneration()
            val outcome = AggregationMaintenance.runPostSyncMaintenance(ctx)
            assertFalse("post-sync maintenance failed", outcome.failed)
            val genAfter = DashboardTileStatisticsCache.currentGeneration()
            assertTrue("retention must invalidate cache: $genBefore -> $genAfter", genAfter > genBefore)
            val rawOld = CirqaDatabase(ctx).use { db ->
                db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM events WHERE kind='reading' AND dashboard_time < ?",
                    arrayOf(CirqaDatabase.timeKey(today.minusDays(1).atStartOfDay(zone).toInstant())),
                ).use { it.moveToFirst(); it.getLong(0) }
            }
            assertTrue("expected compacted old live events, rawOld=$rawOld", rawOld == 0L)
            val steps = DashboardPeriodReader(ctx).read(DashboardMeasurement.STEPS, zone, today, 5, now)
            assertEquals("counter day value must be max (8000), not sum or mean", 8000.0, steps[stepsDay]!!, 0.0)
            val rhr = DashboardPeriodReader(ctx).read(DashboardMeasurement.RESTING_PULSE, zone, today, 5, now)
            assertNull("RHR median for 50/60/100 is not reconstructible from rollup and must not be invented", rhr[rhrDay])
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun n3MissingBatchWithMinimalConfigShowsVisibleUnavailableText() {
        val ctx = isolated("n3-minimal")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString(
            DashboardTilePreferences.CONFIG_KEY,
            DashboardTileCatalog.encodeConfigs(mapOf(DashboardTileCatalog.HEART to emptySet())),
        ).commit()
        val called = CountDownLatch(1)
        val port = DashboardTileBatchReadPort { _, _, _, _ ->
            called.countDown()
            emptyList()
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
                Thread.sleep(350)
                val unavailable = ctx.getString(R.string.dash_unavailable)
                var textViews = emptyList<String>()
                var boxText = ""
                var boxVisible = false
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val box = view.findViewWithTag<View>("tile_insights_Herzfrequenz")
                    boxVisible = box?.visibility == View.VISIBLE
                    textViews = box?.let { descendants(it).filterIsInstance<TextView>().map { tv -> tv.text.toString() } }.orEmpty()
                    boxText = box?.contentDescription?.toString().orEmpty()
                }
                assertTrue(
                    "missing result with minimal config must show a visible unavailable TextView inside the tile, " +
                        "visible=$boxVisible texts=$textViews contentDescription=$boxText",
                    boxVisible && textViews.any { it.contains(unavailable) },
                )
            }
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun n4PopulatedTrendLabelHeightDoesNotGrowAfterBatch() {
        val ctx = isolated("n4-trend-height")
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = now.atZone(zone).toLocalDate()
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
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
            DashboardLayout.Entry(key, visible = key == DashboardTileCatalog.HEART ||
                key == DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION), favorite = true)
        }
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
            val dayStart = today.atStartOfDay(zone).toInstant()
            val elapsed = (now.toEpochMilli() - dayStart.toEpochMilli()).coerceAtLeast(3_600_000L)
            fun todayAt(f: Double) = Instant.ofEpochMilli(dayStart.toEpochMilli() + (elapsed * f).toLong())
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
                    assertTrue("batch should have computed real results", computed.await(8, TimeUnit.SECONDS))
                    val density = ctx.resources.displayMetrics.density
                    val widthPx = (360 * density + 0.5f).toInt()
                    fun measureRespiration(): Int {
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
                    val before = measureRespiration()
                    release.countDown()
                    waitForTag(view, "tile_trend_Atemfrequenz")
                    Thread.sleep(350)
                    val after = measureRespiration()
                    assertEquals("populated trend label must not grow the reserved tile height", before, after)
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

    @Test
    fun n5CanonicalDialogSaveMustKeepStoredFitOptionForDeviceSwitchBack() {
        val app = base.applicationContext
        val store = app.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        val oldLayout = store.getString(DashboardTilePreferences.LAYOUT_KEY, null)
        val oldConfig = store.getString(DashboardTilePreferences.CONFIG_KEY, null)
        val oldSelection = MeasurementDeviceSelectionStore.selectedDeviceId(app)
        try {
            store.edit().remove(DashboardTilePreferences.LAYOUT_KEY).remove(DashboardTilePreferences.CONFIG_KEY).commit()
            assertTrue(DashboardTilePreferences.saveConfigs(app, mapOf(
                DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.BAND_HISTORY),
            )))
            assertTrue(MeasurementDeviceSelectionStore.select(app, "band-A"))
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val view = DashboardOverviewView(activity)
                    val frame = FrameLayout(activity)
                    frame.addView(view, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                    activity.setContentView(frame)
                    view.render(listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test", Instant.now())))
                    view.findViewWithTag<View>("dashboard_customize")!!.performClick()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val dialog = requireNotNull(DialogProbe.current)
                scenario.onActivity { dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick() }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { dialog.dismiss() }
            }
            val saved = DashboardTilePreferences.readConfigs(app)[DashboardTileCatalog.HEART].orEmpty()
            assertTrue(
                "saving in canonical device mode must keep stored FIT option BAND_HISTORY for switching back, got $saved",
                DashboardTileFeature.BAND_HISTORY in saved,
            )
        } finally {
            MeasurementDeviceSelectionStore.clear(app)
            if (oldSelection != null) MeasurementDeviceSelectionStore.select(app, oldSelection)
            store.edit()
                .apply {
                    if (oldLayout == null) remove(DashboardTilePreferences.LAYOUT_KEY) else putString(DashboardTilePreferences.LAYOUT_KEY, oldLayout)
                    if (oldConfig == null) remove(DashboardTilePreferences.CONFIG_KEY) else putString(DashboardTilePreferences.CONFIG_KEY, oldConfig)
                }.commit()
            DashboardTileStatisticsCache.clearForTest()
        }
    }

    @Test
    fun n2LateBatchFromSupersededViewCannotOverwriteCacheOrNewerView() {
        val ctx = isolated("n2-cross-view")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString(
            DashboardTilePreferences.CONFIG_KEY,
            DashboardTileCatalog.encodeConfigs(mapOf(
                DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_AVG),
            )),
        ).commit()
        val now = Instant.parse("2026-12-29T08:00:00Z")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val laterCalls = AtomicInteger(0)
        val portA = DashboardTileBatchReadPort { items, _, _, _ ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            items.map { DashboardTileBatchResult(it.key, controlledStats(it.descriptor, 111.0)) }
        }
        val portB = DashboardTileBatchReadPort { items, _, _, _ ->
            items.map { DashboardTileBatchResult(it.key, controlledStats(it.descriptor, 222.0)) }
        }
        val portC = DashboardTileBatchReadPort { items, _, _, _ ->
            laterCalls.incrementAndGet()
            items.map { DashboardTileBatchResult(it.key, controlledStats(it.descriptor, 333.0)) }
        }
        try {
            val metrics = listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: synthetisch", now))
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val viewA = DashboardOverviewView(ctx).apply { tileBatchReadPort = portA }
                val viewB = DashboardOverviewView(ctx).apply { tileBatchReadPort = portB }
                val viewC = DashboardOverviewView(ctx).apply { tileBatchReadPort = portC }
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(viewA)
                    frame.addView(viewB)
                    activity.setContentView(frame)
                    viewA.render(metrics)
                }
                assertTrue("first view batch did not start", started.await(5, TimeUnit.SECONDS))
                scenario.onActivity { viewB.render(metrics) }
                waitUntil(message = "newer view did not render 222") { allText(viewB).contains("222") }
                release.countDown()
                Thread.sleep(400)
                assertTrue("late batch from superseded view overwrote newer view", allText(viewB).contains("222"))
                assertFalse("late 111 reached newer view", allText(viewB).contains("111"))
                scenario.onActivity { viewC.render(metrics) }
                Thread.sleep(250)
                assertEquals("newest same-input render should reuse cache 222 without new port call", 0, laterCalls.get())
                assertTrue("cache must keep 222, got ${allText(viewC)}", allText(viewC).contains("222"))
                assertFalse("stale 111 must never be cached", allText(viewC).contains("111"))
            }
        } finally {
            release.countDown()
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }
}

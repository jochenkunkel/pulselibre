package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.gamification.ChallengesActivity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent re-review probes for #1418 (2026-12-29). Synthetic isolated data; no product changes. */
@RunWith(AndroidJUnit4::class)
class Dashboard1418RereviewInstrumentedTest {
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
    private val reviewDay: LocalDate = LocalDate.of(2026, 12, 25)

    private fun isolated(label: String, configuration: Configuration? = null): IsolatedContext {
        val localized = if (configuration != null) base.createConfigurationContext(configuration) else base
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "dash1418-rr-$label-").toFile()
        val ctx = IsolatedContext(localized, root, "dash1418rr-${System.nanoTime()}")
        DashboardTileStatisticsCache.clearForTest()
        CirqaDatabase(ctx).use { it.readableDatabase }
        return ctx
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun waitForTag(view: View, tagName: String, timeoutMs: Long = 10_000L): View {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found: View? = null
            instrumentation.runOnMainSync { found = view.findViewWithTag(tagName) }
            if (found != null) return found
            Thread.sleep(30)
        }
        throw AssertionError("view tag '$tagName' not found")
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

    private fun allText(view: View): String = descendants(view).flatMap { v ->
        listOfNotNull((v as? TextView)?.text?.toString(), v.contentDescription?.toString())
    }.joinToString(" | ")

    private fun line(service: Int, key: String, value: Long, at: Instant): String =
        """{"schema":1,"type":"reading","received_at_utc":"$at","service":$service,"$key":$value}"""

    private fun canonical(device: String, metric: String, at: Long, value: Double, unit: String, id: String) =
        CanonicalObservationRecord(device, metric, at, value, unit, id, at + 100L)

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
    fun todayLiveAndFitEqualValueWithoutSharedIdentityStaysDistinct() {
        val ctx = isolated("today-livefit")
        val zone = ZoneId.of("Europe/Berlin")
        val today = LocalDate.of(2026, 12, 25)
        val now = today.atTime(12, 0).atZone(zone).toInstant()
        val live70 = today.atTime(10, 0).atZone(zone).toInstant()
        val live80 = today.atTime(10, 10).atZone(zone).toInstant()
        val fit70 = today.atTime(10, 3).atZone(zone).toInstant()
        try {
            CirqaDatabase(ctx).use { db ->
                assertTrue(db.insertLine(line(6, "bpm", 70L, live70)))
                assertTrue(db.insertLine(line(6, "bpm", 80L, live80)))
            }
            val reader = TileInsightReader(
                ctx,
                fitReaderFactory = { FitHistoryReader(fitPort(listOf(ProjectionPoint(fit70.toEpochMilli(), 70.0, "bpm")), fit70)) },
            )
            val insight = reader.read(DashboardMeasurement.PULSE, zone, now)
            val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
            val stats = DashboardStatisticsCalculator.summarize(descriptor, insight, emptyMap(), today)
            assertEquals(
                "equal live/FIT values at different timestamps are distinct without shared identity: (70+70+80)/3",
                (70.0 + 70.0 + 80.0) / 3.0,
                stats.todayAverage.value!!,
                0.001,
            )
            assertEquals("today count must be 3", 3, stats.todayCount)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun completeDayLiveAndFitEqualValueWithoutSharedIdentityStaysDistinct() {
        val ctx = isolated("period-livefit")
        val zone = ZoneId.of("Europe/Berlin")
        val today = LocalDate.of(2026, 12, 25)
        val day = LocalDate.of(2026, 12, 24)
        val now = today.atTime(12, 0).atZone(zone).toInstant()
        val live70 = day.atTime(10, 0).atZone(zone).toInstant()
        val live80 = day.atTime(10, 10).atZone(zone).toInstant()
        val fit70 = day.atTime(10, 3).atZone(zone).toInstant()
        try {
            val port = fitPort(listOf(ProjectionPoint(fit70.toEpochMilli(), 70.0, "bpm")), fit70)
            val reader = DashboardPeriodReader(
                ctx,
                dailyValueReadPort = DailyValueReadPort { _, _, _ -> listOf(live70 to 70.0, live80 to 80.0) },
                selectionProvider = { CanonicalDeviceSelection.CirqaDefault },
                fitReaderFactory = { FitHistoryReader(port) },
            )
            assertEquals((70.0 + 70.0 + 80.0) / 3.0, reader.read(DashboardMeasurement.PULSE, zone, today, 2, now)[day]!!, 0.001)
        } finally {
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun canonicalDeviceSelectionUsesOnlySelectedDeviceForRhrMedianAndStepsReset() {
        val ctx = isolated("canonical-select")
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = now.atZone(zone).toLocalDate()
        val day = DashboardDay(today, zone)
        val elapsed = (now.toEpochMilli() - day.start.toEpochMilli()).coerceAtLeast(60_000L)
        fun todayAt(fraction: Double) = Instant.ofEpochMilli(day.start.toEpochMilli() + (elapsed * fraction).toLong())
        val yesterday = today.minusDays(1)
        fun yAt(hour: Int) = yesterday.atTime(hour, 0).atZone(zone).toInstant()
        val a = "band-A"
        val b = "band-B"
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val records = listOf(
                canonical(a, "resting_heart_rate", todayAt(0.2).toEpochMilli(), 50.0, "bpm", "a-rhr-1"),
                canonical(a, "resting_heart_rate", todayAt(0.4).toEpochMilli(), 60.0, "bpm", "a-rhr-2"),
                canonical(a, "resting_heart_rate", todayAt(0.6).toEpochMilli(), 100.0, "bpm", "a-rhr-3"),
                canonical(a, "resting_heart_rate", yAt(10).toEpochMilli(), 50.0, "bpm", "a-rhr-y1"),
                canonical(a, "resting_heart_rate", yAt(11).toEpochMilli(), 60.0, "bpm", "a-rhr-y2"),
                canonical(a, "resting_heart_rate", yAt(12).toEpochMilli(), 100.0, "bpm", "a-rhr-y3"),
                canonical(a, "steps", yAt(9).toEpochMilli(), 8000.0, "count", "a-steps-1"),
                canonical(a, "steps", yAt(10).toEpochMilli(), 200.0, "count", "a-steps-2"),
                canonical(a, "steps", yAt(11).toEpochMilli(), 500.0, "count", "a-steps-3"),
                canonical(b, "resting_heart_rate", todayAt(0.2).toEpochMilli(), 90.0, "bpm", "b-rhr-1"),
                canonical(b, "resting_heart_rate", todayAt(0.4).toEpochMilli(), 92.0, "bpm", "b-rhr-2"),
                canonical(b, "resting_heart_rate", todayAt(0.6).toEpochMilli(), 94.0, "bpm", "b-rhr-3"),
                canonical(b, "resting_heart_rate", yAt(10).toEpochMilli(), 90.0, "bpm", "b-rhr-y1"),
                canonical(b, "resting_heart_rate", yAt(11).toEpochMilli(), 92.0, "bpm", "b-rhr-y2"),
                canonical(b, "resting_heart_rate", yAt(12).toEpochMilli(), 94.0, "bpm", "b-rhr-y3"),
                canonical(b, "steps", yAt(9).toEpochMilli(), 1000.0, "count", "b-steps-1"),
                canonical(b, "steps", yAt(10).toEpochMilli(), 1100.0, "count", "b-steps-2"),
                canonical(b, "steps", yAt(11).toEpochMilli(), 1200.0, "count", "b-steps-3"),
            )
            val append = DatabaseCanonicalObservationStore(ctx).use { it.appendAtomic(records) }
            assertTrue("canonical seed must commit: $append", append.committed)
            assertTrue(DashboardTilePreferences.saveConfigs(ctx, mapOf(
                DashboardTileCatalog.idFor(DashboardMeasurement.RESTING_PULSE) to
                    setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG),
                DashboardTileCatalog.STEPS to setOf(DashboardTileFeature.WEEK_AVG),
            )))
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, a))
            val metrics = listOf(
                DashboardMetric("Ruhepuls", "60 bpm", "Quelle: FIT · Gerät: $a · Qualität: UNATTESTED", now),
                DashboardMetric("Schritte (Tageszähler)", "500", "Quelle: FIT · Gerät: $a · Qualität: UNATTESTED", now),
                DashboardMetric("Schrittziel", "10000", ""),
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
                waitForTag(view, "tile_week_avg_Ruhepuls")
                waitForTag(view, "tile_week_avg_Schritte heute")
                val rhrToday = view.findViewWithTag<View>("tile_today_today_avg_Ruhepuls")!!
                val rhrAvgA = view.findViewWithTag<TextView>("tile_week_avg_Ruhepuls")!!.text.toString()
                val stepsAvgA = view.findViewWithTag<TextView>("tile_week_avg_Schritte heute")!!.text.toString()
                assertTrue("band-A RHR today median 60: ${allText(rhrToday)}", allText(rhrToday).contains("60"))
                assertTrue("band-A RHR week median 60: $rhrAvgA", rhrAvgA.contains("60"))
                assertTrue("band-A steps week max 8000: $stepsAvgA", Regex("8[.,]000").containsMatchIn(stepsAvgA))
                assertFalse("band-B 92/94/90 must not leak into band-A: ${allText(view)}",
                    allText(view).contains("92 bpm") || allText(view).contains("94 bpm") || allText(view).contains("90 bpm"))
                assertFalse("band-B steps 1200 must not leak into band-A: $stepsAvgA",
                    Regex("1[.,]200").containsMatchIn(stepsAvgA))

                assertTrue(MeasurementDeviceSelectionStore.select(ctx, b))
                scenario.onActivity {
                    view.render(listOf(
                        DashboardMetric("Ruhepuls", "92 bpm", "Quelle: FIT · Gerät: $b · Qualität: UNATTESTED", now),
                        DashboardMetric("Schritte (Tageszähler)", "1200", "Quelle: FIT · Gerät: $b · Qualität: UNATTESTED", now),
                        DashboardMetric("Schrittziel", "10000", ""),
                    ))
                }
                waitUntil(message = "band-B stats did not replace band-A stats") {
                    val today = view.findViewWithTag<View>("tile_today_today_avg_Ruhepuls")
                    val week = view.findViewWithTag<TextView>("tile_week_avg_Ruhepuls")
                    val steps = view.findViewWithTag<TextView>("tile_week_avg_Schritte heute")
                    today != null && week != null && steps != null &&
                        allText(today).contains("92") && week.text.contains("92") &&
                        Regex("1[.,]200").containsMatchIn(steps.text.toString())
                }
                assertTrue("band-A RHR 60 must not remain after switch", !allText(view).contains("60 bpm"))
                val stepsAvgB = view.findViewWithTag<TextView>("tile_week_avg_Schritte heute")!!.text.toString()
                assertFalse("band-A steps 8000 must not remain after switch: $stepsAvgB",
                    Regex("8[.,]000").containsMatchIn(stepsAvgB))
            }
        } finally {
            MeasurementDeviceSelectionStore.clear(ctx)
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun lateBatchResultCannotRenderOverNewerRenderButCanOverwriteSameCacheEntry() {
        val ctx = isolated("cache-race")
        val now = Instant.parse("2026-12-29T08:00:00Z")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        DashboardTileStatisticsCache.clearForTest()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val port = DashboardTileBatchReadPort { items, _, _, _ ->
            val call = calls.incrementAndGet()
            if (call == 1) {
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                items.map { DashboardTileBatchResult(it.key, controlledStats(it.descriptor, 111.0)) }
            } else {
                items.map { DashboardTileBatchResult(it.key, controlledStats(it.descriptor, 222.0)) }
            }
        }
        try {
            val metrics = listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: synthetisch", now))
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
                assertTrue("first batch did not start", firstStarted.await(5, TimeUnit.SECONDS))
                scenario.onActivity { view.render(metrics) }
                waitUntil(message = "second batch result 222 was not rendered") { allText(view).contains("222") }
                releaseFirst.countDown()
                Thread.sleep(400)
                assertEquals("late first batch result must not overwrite newer UI", true, allText(view).contains("222"))
                assertFalse("late first batch 111 must not be shown", allText(view).contains("111") && !allText(view).contains("222"))
                // A third render with identical key must show the newer result 222, not the late 111 written to cache.
                scenario.onActivity { view.render(metrics) }
                Thread.sleep(250)
                val text = allText(view)
                assertTrue("cache must keep newer 222 result, got: $text", text.contains("222") || !text.contains("111"))
                assertFalse("late first batch result 111 overwrote the cache for the same key: $text", text.contains("111"))
            }
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun failedBatchResultLeavesInvisibleReservedHeightWithoutUnavailableStat() {
        val ctx = isolated("failed-batch")
        val now = Instant.parse("2026-12-29T08:00:00Z")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        DashboardTileStatisticsCache.clearForTest()
        val called = CountDownLatch(1)
        val port = DashboardTileBatchReadPort { _, _, _, _ ->
            called.countDown()
            emptyList()
        }
        try {
            val metrics = listOf(DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: synthetisch", now))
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
                assertTrue("batch did not run", called.await(5, TimeUnit.SECONDS))
                Thread.sleep(300)
                var box: View? = null
                var visible = false
                var childCount = 0
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    box = view.findViewWithTag("tile_insights_Herzfrequenz")
                    visible = box?.visibility == View.VISIBLE
                    childCount = (box as? ViewGroup)?.childCount ?: 0
                }
                assertNotNull("insights box exists", box)
                assertTrue("expected visible unavailable state after failed batch, visibility=${box?.visibility}, children=$childCount, text=${allText(view)}",
                    visible && (allText(view).contains(ctx.getString(R.string.dash_unavailable))))
            }
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun layoutAt320DpTwoXFontFourLocalesAndDarkHasNoOverflowEllipsisOrOverlap() {
        val metrics = DashboardMeasurement.entries.filter { it != DashboardMeasurement.GOAL }.map { m ->
            DashboardMetric(m.title, "Keine Messdaten", "Quelle: synthetisch", Instant.parse("2026-12-29T08:00:00Z"))
        } + listOf(
            DashboardMetric("Schrittziel", "10000", ""),
            DashboardMetric("Schlaf", "Keine Messdaten", "Quelle: synthetisch"),
            DashboardMetric("Ground Rules", "Quellen & Grenzen", "Quelle: synthetisch"),
        )
        val cases = listOf(
            Triple("de", false, Configuration.UI_MODE_NIGHT_NO),
            Triple("en", false, Configuration.UI_MODE_NIGHT_NO),
            Triple("es", false, Configuration.UI_MODE_NIGHT_NO),
            Triple("fr", false, Configuration.UI_MODE_NIGHT_NO),
            Triple("de", true, Configuration.UI_MODE_NIGHT_YES),
        )
        for ((tag, night, mode) in cases) {
            val config = Configuration(base.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(tag))
                fontScale = 2f
                screenWidthDp = 320
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            }
            val ctx = isolated("layout-$tag-$night", config)
            val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            val configs = DashboardTileCatalog.descriptors().filter { it.supportedFeatures.isNotEmpty() }
                .associate { it.id to it.supportedFeatures }
            try {
                DashboardTilePreferences.saveConfigs(ctx, configs)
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
                    waitForTag(view, "tile_today_stats_Herzfrequenz")
                    Thread.sleep(200)
                    var violations = ""
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        val widthPx = (320 * view.resources.displayMetrics.density + 0.5f).toInt()
                        view.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                        )
                        view.layout(0, 0, widthPx, view.measuredHeight.coerceAtLeast(1))
                        violations = layoutViolations(view, widthPx)
                    }
                    assertTrue("[$tag dark=$night] layout violations:\n$violations", violations.isEmpty())
                }
            } finally {
                prefs.edit().clear().commit()
                DashboardTileStatisticsCache.clearForTest()
                ctx.cleanup()
            }
        }
    }

    @Test
    fun b6FiveMinuteRuleDropsDistinctSameValueMeasurementsAtInclusiveBoundary() {
        val liveAt = reviewDay.atTime(10, 0).atZone(berlin).toInstant()
        val atBoundary = liveAt.plusSeconds(300)
        val justOutside = liveAt.plusSeconds(301)
        // B6 requirement: equal value is NOT an identity proof; two genuine same-value measurements stay two.
        assertEquals(
            "distinct same-value live/FIT measurements at exactly 5 min must not be collapsed",
            2,
            DashboardPeriodReader.mergeLiveAndFit(listOf(liveAt to 60.0), listOf(atBoundary to 60.0)).size,
        )
        assertEquals(
            "outside the window both readings remain",
            2,
            DashboardPeriodReader.mergeLiveAndFit(listOf(liveAt to 60.0), listOf(justOutside to 60.0)).size,
        )
    }

    @Test
    fun b6FiveMinuteRuleWithMultipleCandidatesIsOrderAsymmetric() {
        val t = reviewDay.atTime(10, 0).atZone(berlin).toInstant()
        val liveOneFitTwo = DashboardPeriodReader.mergeLiveAndFit(
            listOf(t to 60.0), listOf(t.plusSeconds(120) to 60.0, t.plusSeconds(240) to 60.0),
        )
        val liveTwoFitOne = DashboardPeriodReader.mergeLiveAndFit(
            listOf(t to 60.0, t.plusSeconds(240) to 60.0), listOf(t.plusSeconds(120) to 60.0),
        )
        assertEquals("live=1/FIT=2 keeps $liveOneFitTwo, live=2/FIT=1 keeps $liveTwoFitOne", 3, liveOneFitTwo.size)
        assertEquals("live=2/FIT=1 must also keep all 3, got $liveTwoFitOne", 3, liveTwoFitOne.size)
    }

    @Test
    fun b6FiveMinuteRuleAcrossLocalMidnightChangesNextDayAverage() {
        val d1 = reviewDay
        val d2 = reviewDay.plusDays(1)
        val live = listOf(d1.atTime(23, 58).atZone(berlin).toInstant() to 60.0)
        val fit = listOf(
            d2.atTime(0, 2).atZone(berlin).toInstant() to 60.0,
            d2.atTime(12, 0).atZone(berlin).toInstant() to 70.0,
        )
        val merged = DashboardPeriodReader.mergeLiveAndFit(live, fit)
        val daily = DashboardDailyValues.summarize(merged, DashboardMeasurement.PULSE, berlin, d1, d2.plusDays(1))
        assertEquals("d2 has two distinct measurements 60 and 70 -> mean 65", 65.0, daily[d2]!!, 0.0)
    }

    @Test
    fun restingPulseMedianChangesWhenFiveMinuteRuleDropsSameValueReading() {
        val t0 = reviewDay.atTime(10, 0).atZone(berlin).toInstant()
        val live = listOf(t0 to 60.0, reviewDay.atTime(12, 0).atZone(berlin).toInstant() to 70.0)
        val fit = listOf(t0.plusSeconds(120) to 60.0)
        val rawMedian = DashboardDailyValues.summarize(live + fit, DashboardMeasurement.RESTING_PULSE, berlin, reviewDay, reviewDay.plusDays(1))[reviewDay]!!
        val mergedMedian = DashboardDailyValues.summarize(
            DashboardPeriodReader.mergeLiveAndFit(live, fit), DashboardMeasurement.RESTING_PULSE, berlin, reviewDay, reviewDay.plusDays(1),
        )[reviewDay]!!
        assertEquals("both real 60 readings -> median 60", 60.0, rawMedian, 0.0)
        assertEquals("heuristic drop would change median to 65", 60.0, mergedMedian, 0.0)
    }


    @Test
    fun nightAndHrvSpecialTileSwitchesHideAllIndicatorCells() {
        val ctx = isolated("special-off")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            assertTrue(DashboardTilePreferences.saveConfigs(ctx, mapOf(
                DashboardTileCatalog.NIGHT to emptySet(),
                DashboardTileCatalog.HRV to emptySet(),
                DashboardTileCatalog.SLEEP to emptySet(),
            )))
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                    activity.setContentView(frame)
                    view.render(emptyList())
                }
                waitForTag(view, "dashboard_night_oxygen_insights")
                waitForTag(view, "dashboard_hrv")
                Thread.sleep(400)
                val tags = descendants(view).mapNotNull { it.tag?.toString() }
                assertTrue("no night indicator cells should exist: $tags",
                    tags.none { it.startsWith("indicator_night_") || it.startsWith("indicator_hrv_") })
                assertTrue("night mandatory footer must remain",
                    allText(view).contains(ctx.getString(R.string.ov_night_footer)))
                assertTrue("hrv provenance/note must remain",
                    view.findViewWithTag<View>("dashboard_hrv_note") != null)
            }
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    @Test
    fun applyCompatibleTargetSelectionCanLeaveTargetUnchanged() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var savedConfigs: Map<String, Set<DashboardTileFeature>>? = null
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val initial = listOf(
            DashboardLayout.Entry(DashboardTileCatalog.HEART),
            DashboardLayout.Entry(DashboardTileCatalog.STEPS),
        )
        ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                dialog = showDashboardCustomize(
                    activity, initial, onSave = {}, onReset = {},
                    initialConfigs = mapOf(
                        DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG),
                        DashboardTileCatalog.STEPS to setOf(
                            DashboardTileFeature.GOAL, DashboardTileFeature.GOAL_PROGRESS, DashboardTileFeature.WEEK_MIN,
                        ),
                    ),
                    onSaveConfigs = { savedConfigs = it },
                )
            }
            val decor = requireNotNull(dialog.window).decorView
            scenario.onActivity { decor.findViewWithTag<View>("customize_toggle_${DashboardTileCatalog.HEART}")!!.performClick() }
            scenario.onActivity {
                decor.findViewWithTag<View>("customize_apply_${DashboardTileCatalog.HEART}")!!.performClick()
                assertNotNull("target checkbox must exist",
                    decor.findViewWithTag<View>("customize_apply_target_${DashboardTileCatalog.HEART}_${DashboardTileCatalog.STEPS}"))
                assertNotNull("explicit confirmation must exist",
                    decor.findViewWithTag<View>("customize_apply_confirm_${DashboardTileCatalog.HEART}"))
                decor.findViewWithTag<View>("customize_apply_target_${DashboardTileCatalog.HEART}_${DashboardTileCatalog.STEPS}")!!.performClick()
                decor.findViewWithTag<View>("customize_apply_confirm_${DashboardTileCatalog.HEART}")!!.performClick()
            }
            scenario.onActivity { dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick() }
            instrumentation.waitForIdleSync()
        }
        val steps = requireNotNull(savedConfigs)[DashboardTileCatalog.STEPS]!!
        assertEquals("unselected target must keep its original config",
            setOf(DashboardTileFeature.GOAL, DashboardTileFeature.GOAL_PROGRESS, DashboardTileFeature.WEEK_MIN), steps)
    }

    @Test
    fun productionRenderUsesOneBatchDiagnosticAndOneSession() {
        val ctx = isolated("batch-diag")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val metrics = listOf(
            DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test", Instant.now()),
            DashboardMetric("Ruhepuls", "58 bpm", "Quelle: Test", Instant.now()),
            DashboardMetric("Atmung", "14 / min", "Quelle: Test", Instant.now()),
            DashboardMetric("Schritte (Tageszähler)", "136", "Quelle: Test", Instant.now()),
            DashboardMetric("Schrittziel", "10000", ""),
        )
        try {
            DashboardTileBatchDiagnostics.reset()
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
                waitForTag(view, "tile_today_stats_Herzfrequenz")
                assertEquals(1L, DashboardTileBatchDiagnostics.batchCalls())
                assertTrue(DashboardTileBatchDiagnostics.lastBatchSize >= 4)
                assertEquals(1, DashboardTileBatchDiagnostics.lastDatabaseSessions)
            }
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }


    private fun dayStartMs(daysAgo: Long): Long =
        LocalDate.now(ZoneId.systemDefault()).minusDays(daysAgo).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun commitFitDays(ctx: IsolatedContext, sha: String, daysAgo: List<Long>, samplesPerDay: Int) {
        val observations = ArrayList<FitHistoricalObservations.Observation>()
        var ordinal = 1
        for (day in daysAgo) {
            val start = dayStartMs(day) + 12L * 3_600_000L
            repeat(samplesPerDay) { i ->
                observations += FitHistoricalObservations.Observation(
                    metric = FitHistoricalObservations.Metric.HEART_RATE,
                    timestampEpochMillis = start + i * 5L * 60_000L,
                    value = 60.0 + (ordinal % 20),
                    unit = "bpm",
                    sourceFileSha256 = sha,
                    recordOrdinal = ordinal,
                    globalMessageNumber = 55,
                    fieldNumber = 27,
                    quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                    timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                    idempotencyKey = "$sha-$ordinal",
                    duplicateFingerprint = "$sha-fp-$ordinal",
                )
                ordinal++
            }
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
    fun rawRetentionCompactsDataUsedByPeriodStatsAndDoesNotInvalidateCache() {
        val ctx = isolated("retention-period")
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = now.atZone(zone).toLocalDate()
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val settings = AggregationPreferences.Settings(1, de.pulselibre.datenaggregation.AggregationPolicy.defaults().toMutableMap().apply {
                put(de.pulselibre.datenaggregation.Resolution.FIVE_MINUTES,
                    de.pulselibre.datenaggregation.Retention(true, java.time.Duration.ofDays(365)))
                put(de.pulselibre.datenaggregation.Resolution.FIFTEEN_MINUTES,
                    de.pulselibre.datenaggregation.Retention(true, java.time.Duration.ofDays(365)))
            })
            AggregationPreferences.save(ctx, settings)
            val sha = "a".repeat(64)
            commitFitDays(ctx, sha, listOf(3L, 2L), samplesPerDay = 12)
            DashboardTileStatisticsCache.clearForTest()
            val genBefore = DashboardTileStatisticsCache.currentGeneration()
            val outcome = AggregationMaintenance.runPostSyncMaintenance(ctx)
            assertFalse("post-sync maintenance failed", outcome.failed)
            val rawOld = CirqaDatabase(ctx).use { db ->
                db.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations WHERE metric='heart_rate' AND measured_at_ms < ?",
                    arrayOf((dayStartMs(1)).toString()),
                ).use { it.moveToFirst(); it.getLong(0) }
            }
            val genAfter = DashboardTileStatisticsCache.currentGeneration()
            val period = DashboardPeriodReader(ctx).read(DashboardMeasurement.PULSE, zone, today, 5, now)
            val day2 = period[today.minusDays(2)]
            val day3 = period[today.minusDays(3)]
            // Sanity: retention must actually have compacted the raw rows.
            assertTrue("expected compacted raw FIT observations, rawOld=$rawOld", rawOld == 0L)
            assertTrue(
                "retention deletion must invalidate stats cache (gen $genBefore -> $genAfter) and " +
                    "period stats must still derive old days from rollups (day2=$day2, day3=$day3, map=$period)",
                genAfter > genBefore && day2 != null && day3 != null,
            )
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }

    private fun layoutViolations(root: View, widthPx: Int): String {
        val out = StringBuilder()
        val rects = ArrayList<Pair<TextView, Rect>>()
        fun visit(v: View, offsetX: Int, offsetY: Int) {
            if (v.visibility != View.VISIBLE) return
            val left = offsetX + v.left
            val top = offsetY + v.top
            if (v is TextView && !v.text.isNullOrEmpty()) {
                if (left < 0 || left + v.width > widthPx + 1) {
                    out.append("out-of-bounds '${v.text}' left=$left right=${left + v.width} width=$widthPx\n")
                }
                val layout = v.layout
                if (layout == null) {
                    out.append("no-layout '${v.text}'\n")
                } else {
                    val available = (v.width - v.compoundPaddingLeft - v.compoundPaddingRight).coerceAtLeast(1)
                    for (line in 0 until layout.lineCount) {
                        if (layout.getEllipsisCount(line) > 0) out.append("ellipsis '${v.text}'\n")
                        if (layout.getLineRight(line) > available + 1f) {
                            out.append("line-overflow '${v.text}' line=$line right=${layout.getLineRight(line)} available=$available\n")
                        }
                        if (line > 0) {
                            val start = layout.getLineStart(line)
                            val text = v.text.toString()
                            if (start in 1 until text.length) {
                                val prev = text[start - 1]
                                val wordStart = text.lastIndexOf(' ', start - 1).let { if (it < 0) 0 else it + 1 }
                                val wordEnd = text.indexOf(' ', start).let { if (it < 0) text.length else it }
                                val word = text.substring(wordStart, wordEnd)
                                if (!prev.isWhitespace() && prev != '/' && prev != '-') {
                                    val wordWidth = v.paint.measureText(word)
                                    if (wordWidth <= available) out.append("mid-word-break '$word' in '${v.text}'\n")
                                }
                            }
                        }
                    }
                }
                rects += v to Rect(left, top, left + v.width, top + v.height)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) visit(v.getChildAt(i), left, top)
            }
        }
        visit(root, 0, 0)
        for (i in rects.indices) for (j in i + 1 until rects.size) {
            val (a, ra) = rects[i]
            val (b, rb) = rects[j]
            val overlap = Rect(ra)
            if (overlap.intersect(rb) && overlap.width() > 1 && overlap.height() > 1) {
                out.append("overlap '${a.text}' ${ra.toShortString()} with '${b.text}' ${rb.toShortString()}\n")
            }
        }
        return out.toString()
    }

    @Test
    fun backupRestoreAndFreshContextKeepMigratedConfigAndInvalidateCache() {
        val ctx = isolated("backup-restore")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            // Legacy title-based config/layout must migrate and flow through the productive backup/restore path.
            val legacyLayout = DashboardLayout.encode(listOf(
                DashboardLayout.Entry("Herzfrequenz", visible = true, favorite = true),
                DashboardLayout.Entry("Atemfrequenz", visible = false, favorite = false),
            ))
            val legacyConfig = listOf(
                "Herzfrequenz\u001eweek_avg,today_avg",
                "Atemfrequenz\u001emonth_avg,sources",
            ).joinToString("\u001f")
            prefs.edit()
                .putString(DashboardTilePreferences.LAYOUT_KEY, legacyLayout)
                .putString(DashboardTilePreferences.CONFIG_KEY, legacyConfig)
                .commit()
            val keys = listOf(
                DashboardTileCatalog.HEART,
                DashboardTileCatalog.SPO2,
                DashboardTileCatalog.SLEEP,
                DashboardTileCatalog.NIGHT,
                DashboardTileCatalog.HRV,
                DashboardTileCatalog.STEPS,
                DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION),
            )
            val migratedLayout = DashboardTilePreferences.readLayout(ctx, keys)
            val migratedConfig = DashboardTilePreferences.readConfigs(ctx)
            assertEquals(setOf(DashboardTileFeature.WEEK_AVG, DashboardTileFeature.TODAY_AVG), migratedConfig[DashboardTileCatalog.HEART])
            assertEquals(
                setOf(DashboardTileFeature.MONTH_AVG, DashboardTileFeature.SOURCES),
                migratedConfig[DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION)],
            )
            assertTrue(migratedLayout.single { it.key == DashboardTileCatalog.HEART }.favorite)
            assertFalse(migratedLayout.single { it.key == DashboardTileCatalog.idFor(DashboardMeasurement.RESPIRATION) }.visible)
            assertTrue(DashboardTilePreferences.save(ctx, migratedLayout, migratedConfig))
            // apply() persistence: wait for the disk XML to contain the migrated stable config.
            val diskPref = File(base.dataDir, "shared_prefs/${ctx.prefix}_${ctx.root.name}_${DashboardTilePreferences.STORE}.xml")
            fun diskText(): String = if (diskPref.isFile) runCatching { diskPref.readText() }.getOrDefault("") else ""
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline &&
                !(diskText().contains("tile_config_v1") && diskText().contains("metric_pulse"))) {
                Thread.sleep(50)
            }
            val persisted = diskText()
            assertTrue("apply() did not persist tile_config_v1 to disk: ${diskPref.absolutePath}, content=$persisted",
                diskPref.isFile && persisted.contains("tile_config_v1"))
            assertTrue("disk prefs missing migrated stable id: ${diskPref.absolutePath}, content=$persisted",
                persisted.contains("metric_pulse"))

            val bytes = ByteArrayOutputStream().use { out ->
                DatabaseBackup.write(ctx, out)
                out.toByteArray()
            }
            assertTrue("backup archive must not be empty", bytes.size > 1000)
            // Change config after backup.
            assertTrue(DashboardTilePreferences.saveConfigs(ctx, mapOf(
                DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_MIN),
            )))
            assertEquals(setOf(DashboardTileFeature.TODAY_MIN), DashboardTilePreferences.readConfigs(ctx)[DashboardTileCatalog.HEART])
            val genBefore = DashboardTileStatisticsCache.currentGeneration()
            val restored = ByteArrayInputStream(bytes).use { input ->
                DatabaseBackup.prepareRestore(ctx, input).use { plan ->
                    DatabaseBackup.restore(ctx, plan, includeData = true, includeSettings = true)
                    true
                }
            }
            assertTrue(restored)
            assertTrue("restore must invalidate dashboard stats cache",
                DashboardTileStatisticsCache.currentGeneration() > genBefore)
            assertEquals("restored migrated config must survive full backup/restore", migratedConfig, DashboardTilePreferences.readConfigs(ctx))
            assertEquals("restored layout must survive full backup/restore", migratedLayout,
                DashboardTilePreferences.readLayout(ctx, keys))

            // Simulated process restart: a fresh wrapper on the same backing root/prefs reads the same stable config.
            val restarted = IsolatedContext(base, ctx.root, ctx.prefix)
            assertEquals(migratedConfig, DashboardTilePreferences.readConfigs(restarted))
            assertEquals(migratedLayout, DashboardTilePreferences.readLayout(restarted, keys))
            val rendered = DashboardOverviewView(restarted)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                rendered.render(listOf(
                    DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test"),
                    DashboardMetric("Atemfrequenz", "15 /min", "Quelle: Test"),
                ))
            }
            assertNotNull("visible legacy tile renders after restore/restart",
                rendered.findViewWithTag<View>("dashboard_metric_Herzfrequenz"))
            assertNull("hidden migrated tile stays hidden after restore/restart",
                rendered.findViewWithTag<View>("dashboard_metric_Atemfrequenz"))
        } finally {
            prefs.edit().clear().commit()
            DashboardTileStatisticsCache.clearForTest()
            ctx.cleanup()
        }
    }
}

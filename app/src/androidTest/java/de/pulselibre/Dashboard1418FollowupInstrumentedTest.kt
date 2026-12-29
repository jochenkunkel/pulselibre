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
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Follow-up regression/acceptance probes for #1418 B1–B16. Synthetic isolated data only. */
@RunWith(AndroidJUnit4::class)
class Dashboard1418FollowupInstrumentedTest {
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

    private fun isolated(label: String, configuration: Configuration? = null): IsolatedContext {
        val raw = ApplicationProvider.getApplicationContext<Context>()
        val base = if (configuration != null) raw.createConfigurationContext(configuration) else raw
        val root = Files.createTempDirectory(raw.cacheDir.toPath(), "dash1418-follow-$label-").toFile()
        val ctx = IsolatedContext(base, root, "dash1418follow-${System.nanoTime()}")
        // Create the fresh schema before parallel readers start; otherwise multiple first-open helpers can race.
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

    private fun rec(device: String, metric: String, at: Long, value: Double, unit: String, id: String) =
        CanonicalObservationRecord(device, metric, at, value, unit, id, at + 100L)

    @Test
    fun canonicalBandSelectionKeepsTodayAndPeriodStatisticsOnSelectedDeviceOnly() {
        val ctx = isolated("b3-bands")
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = now.atZone(zone).toLocalDate()
        val day = DashboardDay(today, zone)
        val elapsed = (now.toEpochMilli() - day.start.toEpochMilli()).coerceAtLeast(60_000L)
        fun todayAt(fraction: Double) = Instant.ofEpochMilli(day.start.toEpochMilli() + (elapsed * fraction).toLong())
        val yesterday = today.minusDays(1).atTime(12, 0).atZone(zone).toInstant()
        val alpha = "band-A"
        val beta = "band-B"
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString(
            DashboardTilePreferences.CONFIG_KEY,
            DashboardTileCatalog.encodeConfigs(mapOf(
                DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG),
            )),
        ).commit()
        try {
            val records = listOf(
                rec(alpha, "heart_rate", todayAt(0.2).toEpochMilli(), 65.0, "bpm", "a-hr-1"),
                rec(alpha, "heart_rate", todayAt(0.4).toEpochMilli(), 75.0, "bpm", "a-hr-2"),
                rec(alpha, "heart_rate", yesterday.toEpochMilli(), 60.0, "bpm", "a-hr-y"),
                rec(beta, "heart_rate", todayAt(0.2).toEpochMilli(), 90.0, "bpm", "b-hr-1"),
                rec(beta, "heart_rate", todayAt(0.4).toEpochMilli(), 94.0, "bpm", "b-hr-2"),
                rec(beta, "heart_rate", yesterday.toEpochMilli(), 99.0, "bpm", "b-hr-y"),
            )
            assertTrue(DatabaseCanonicalObservationStore(ctx).use { it.appendAtomic(records) }.committed)
            assertTrue(MeasurementDeviceSelectionStore.select(ctx, alpha))
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                    activity.setContentView(frame)
                    view.render(listOf(DashboardMetric(
                        "Herzfrequenz", "65 bpm", "Quelle: FIT · Gerät: $alpha · Qualität: UNATTESTED", now,
                    )))
                }
                waitForTag(view, "tile_today_stats_Herzfrequenz")
                waitForTag(view, "tile_week_avg_Herzfrequenz")
                val alphaText = allText(view)
                assertTrue("band-A today mean 70 must be shown: $alphaText", alphaText.contains("70"))
                assertTrue("band-A week mean 60 must be shown: $alphaText", alphaText.contains("60"))
                assertFalse("band-B 92/99 must not leak into band-A stats: $alphaText",
                    alphaText.contains("92") || alphaText.contains("99") || alphaText.contains("94"))

                assertTrue(MeasurementDeviceSelectionStore.select(ctx, beta))
                scenario.onActivity {
                    view.render(listOf(DashboardMetric(
                        "Herzfrequenz", "90 bpm", "Quelle: FIT · Gerät: $beta · Qualität: UNATTESTED", now,
                    )))
                }
                waitUntil(message = "band-B stats did not replace band-A stats") {
                    val text = allText(view)
                    text.contains("92") && text.contains("99")
                }
                val betaText = allText(view)
                assertFalse("band-A 70/60 must not remain after device switch: $betaText",
                    betaText.contains("70") || betaText.contains("60"))
            }
        } finally {
            MeasurementDeviceSelectionStore.clear(ctx)
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }

    @Test
    fun insertingNewHistoryInvalidatesCachedPeriodStatisticsForSameReceptionTime() {
        val ctx = isolated("b2-data-insert")
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString(
            DashboardTilePreferences.CONFIG_KEY,
            DashboardTileCatalog.encodeConfigs(mapOf(
                DashboardTileCatalog.HEART to setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG),
            )),
        ).commit()
        val now = Instant.now()
        val receivedAt = now.minusSeconds(5)
        val metric = DashboardMetric("Herzfrequenz", "66 bpm", "Quelle: Test", receivedAt)
        try {
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view)
                    activity.setContentView(frame)
                    view.render(listOf(metric))
                }
                val first = waitForTag(view, "tile_week_avg_Herzfrequenz") as TextView
                val unavailable = ctx.getString(R.string.dash_unavailable)
                assertTrue("without history the period value is unavailable: ${first.text}", first.text.contains(unavailable))
                // A later import inserts a historical day; same head metric/reception timestamp, no config change.
                CirqaDatabase(ctx).use { db ->
                    assertTrue(db.insertLine(line(6, "bpm", 64L,
                        today.minusDays(1).atTime(12, 0).atZone(zone).toInstant())))
                }
                scenario.onActivity { view.render(listOf(metric)) }
                waitUntil(message = "new history was not reflected after cache invalidation") {
                    val tag = view.findViewWithTag<TextView>("tile_week_avg_Herzfrequenz")
                    tag != null && tag.text.contains("64")
                }
                val week = view.findViewWithTag<TextView>("tile_week_avg_Herzfrequenz")
                assertNotNull(week)
                assertFalse(week!!.text.toString().contains(unavailable))
            }
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }

    @Test
    fun sourcesOptionShowsExactlyOneLocalizedPrefixInGermanAndFrench() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        for ((tag, note, expectedPrefix) in listOf(
            Triple("de", "Quelle: synthetisch", "Quelle: "),
            Triple("fr", "Source: synthétique", "Source : "),
        )) {
            val config = Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            val ctx = isolated("b12-$tag", config)
            val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            prefs.edit().putString(
                DashboardTilePreferences.CONFIG_KEY,
                DashboardTileCatalog.encodeConfigs(mapOf(
                    DashboardTileCatalog.HEART to setOf(DashboardTileFeature.SOURCES),
                )),
            ).commit()
            try {
                ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                    val view = DashboardOverviewView(ctx)
                    scenario.onActivity { activity ->
                        val frame = FrameLayout(activity)
                        frame.addView(view)
                        activity.setContentView(frame)
                        view.render(listOf(DashboardMetric("Herzfrequenz", "70 bpm", note, Instant.now())))
                    }
                    val line = waitForTag(view, "tile_sources_Herzfrequenz") as TextView
                    val text = line.text.toString()
                    assertEquals("$tag: ${text}", 1, Regex(Regex.escape(expectedPrefix)).findAll(text).count())
                    assertTrue("$tag: $text", text.startsWith(expectedPrefix))
                    assertFalse("$tag: $text", text.contains("$expectedPrefix$expectedPrefix"))
                }
            } finally {
                prefs.edit().clear().commit()
                ctx.cleanup()
            }
        }
    }

    @Test
    fun oxygenBandsStayVisibleByDefaultAndCanBeSwitchedOff() {
        val ctx = isolated("b8-spo2")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            CirqaDatabase(ctx).use { db ->
                val now = Instant.now()
                assertTrue(db.insertLine(line(19, "spo2_percent", 96L, now.minusSeconds(120))))
                assertTrue(db.insertLine(line(19, "spo2_percent", 97L, now.minusSeconds(60))))
                assertTrue(db.insertLine(line(19, "spo2_percent", 98L, now.minusSeconds(10))))
            }
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                val metric = DashboardMetric("Sauerstoffsättigung · SpO₂", "98 %", "Quelle: Test", Instant.now())
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view)
                    activity.setContentView(frame)
                    view.render(listOf(metric))
                }
                waitForTag(view, "tile_spo2_bands_Sauerstoffsättigung · SpO₂")
                prefs.edit().putString(
                    DashboardTilePreferences.CONFIG_KEY,
                    DashboardTileCatalog.encodeConfigs(mapOf(DashboardTileCatalog.SPO2 to emptySet())),
                ).commit()
                scenario.onActivity { view.render(listOf(metric)) }
                Thread.sleep(400)
                assertNull("disabled SPO2_BANDS must not render the band bar",
                    view.findViewWithTag<View>("tile_spo2_bands_Sauerstoffsättigung · SpO₂"))
            }
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }

    @Test
    fun specialTileContentSwitchesAreOfferedInDialogAndAppliedToNightCard() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val initial = listOf(
            DashboardLayout.Entry(DashboardTileCatalog.SLEEP),
            DashboardLayout.Entry(DashboardTileCatalog.NIGHT),
            DashboardLayout.Entry(DashboardTileCatalog.HRV),
        )
        ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                dialog = showDashboardCustomize(
                    activity, initial, onSave = {}, onReset = {}, onSaveConfigs = {},
                )
            }
            val decor = requireNotNull(dialog.window).decorView
            for ((id, features) in listOf(
                DashboardTileCatalog.SLEEP to listOf("sleep_stages", "sleep_assessment"),
                DashboardTileCatalog.NIGHT to listOf("night_hours", "night_coverage", "night_t90", "night_odi"),
                DashboardTileCatalog.HRV to listOf("hrv_last_night", "hrv_weekly", "hrv_balanced", "hrv_status"),
            )) {
                scenario.onActivity { decor.findViewWithTag<View>("customize_toggle_$id")!!.performClick() }
                for (feature in features) {
                    scenario.onActivity {
                        assertNotNull("$id/$feature switch missing",
                            decor.findViewWithTag<View>("customize_feature_${id}_$feature"))
                    }
                }
            }
            scenario.onActivity { dialog.dismiss() }
            instrumentation.waitForIdleSync()
        }

        val ctx = isolated("b9-night")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString(
            DashboardTilePreferences.CONFIG_KEY,
            DashboardTileCatalog.encodeConfigs(mapOf(DashboardTileCatalog.NIGHT to setOf(DashboardTileFeature.NIGHT_T90))),
        ).commit()
        try {
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view)
                    activity.setContentView(frame)
                    view.render(emptyList())
                }
                waitForTag(view, "indicator_night_t90")
                assertNotNull(view.findViewWithTag<View>("indicator_night_t90"))
                assertNull(view.findViewWithTag<View>("indicator_night_coverage"))
                assertNull(view.findViewWithTag<View>("indicator_night_hours"))
                assertNull(view.findViewWithTag<View>("indicator_night_odi"))
            }
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }

    @Test
    fun applyCompatibleRequiresConfirmationAndPreservesTargetSpecificOptions() {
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
                val confirm = decor.findViewWithTag<View>("customize_apply_confirm_${DashboardTileCatalog.HEART}")
                assertNotNull("confirmation button must exist", confirm)
                confirm!!.performClick()
            }
            scenario.onActivity {
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            }
            instrumentation.waitForIdleSync()
        }
        val steps = requireNotNull(savedConfigs)[DashboardTileCatalog.STEPS]!!
        assertTrue("shared WEEK_AVG is applied", DashboardTileFeature.WEEK_AVG in steps)
        assertTrue("target-only GOAL is preserved", DashboardTileFeature.GOAL in steps)
        assertTrue("target-only GOAL_PROGRESS is preserved", DashboardTileFeature.GOAL_PROGRESS in steps)
        assertFalse("source-only TODAY_AVG is never copied to cumulative steps", DashboardTileFeature.TODAY_AVG in steps)
    }

    @Test
    fun narrowLargeFontDashboardHasNoClippingOverlapOrAvoidableMidWordBreaksInFourLocales() {
        val raw = ApplicationProvider.getApplicationContext<Context>()
        val metrics = listOf(
            DashboardMetric("Herzfrequenz", "Keine Messdaten", "Quelle: Test", Instant.now()),
            DashboardMetric("Sauerstoffsättigung · SpO₂", "Keine Messdaten", "Quelle: Test", Instant.now()),
            DashboardMetric("Schritte (Tageszähler)", "136", "Quelle: Test", Instant.now()),
            DashboardMetric("Schrittziel", "10000", ""),
            DashboardMetric("Stress (Geräteskala)", "Keine Messdaten", "Quelle: Test", Instant.now()),
            DashboardMetric("Atemfrequenz", "Keine Messdaten", "Quelle: Test", Instant.now()),
        )
        for (tag in listOf("de", "en", "es", "fr")) {
            val configuration = Configuration(raw.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(tag))
                fontScale = 2f
                screenWidthDp = 320
            }
            val ctx = isolated("b4-$tag", configuration)
            val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            val configs = DashboardTileCatalog.descriptors().filter { it.supportedFeatures.isNotEmpty() }
                .associate { it.id to it.supportedFeatures }
            prefs.edit().putString(
                DashboardTilePreferences.CONFIG_KEY, DashboardTileCatalog.encodeConfigs(configs),
            ).commit()
            try {
                ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                    val view = DashboardOverviewView(ctx)
                    scenario.onActivity { activity ->
                        val frame = FrameLayout(activity)
                        frame.addView(view)
                        activity.setContentView(frame)
                        view.render(metrics)
                    }
                    waitForTag(view, "tile_today_stats_Herzfrequenz")
                    Thread.sleep(150)
                    var violations = ""
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        val widthPx = (320 * view.resources.displayMetrics.density + 0.5f).toInt()
                        view.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                        )
                        val height = view.measuredHeight.coerceAtLeast(1)
                        view.layout(0, 0, widthPx, height)
                        violations = layoutViolations(view, widthPx)
                    }
                    assertTrue("[$tag] layout violations:\n$violations", violations.isEmpty())
                }
            } finally {
                prefs.edit().clear().commit()
                ctx.cleanup()
            }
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
                    val padLeft = v.compoundPaddingLeft
                    val available = (v.width - padLeft - v.compoundPaddingRight).coerceAtLeast(1)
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
                                    if (wordWidth <= available) {
                                        out.append("mid-word-break '$word' in '${v.text}'\n")
                                    }
                                }
                            }
                        }
                    }
                }
                rects += v to Rect(left, top, left + v.width, top + v.height)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val child = v.getChildAt(i)
                    visit(child, left, top)
                }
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
    fun renderUsesSingleBatchAndSingleDatabaseSessionForNumericTiles() {
        val ctx = isolated("b11-batch")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val metrics = listOf(
            DashboardMetric("Herzfrequenz", "70 bpm", "Quelle: Test", Instant.now()),
            DashboardMetric("Ruhepuls", "58 bpm", "Quelle: Test", Instant.now()),
            DashboardMetric("Sauerstoffsättigung · SpO₂", "97 %", "Quelle: Test", Instant.now()),
            DashboardMetric("Stress (Geräteskala)", "34 / 100", "Quelle: Test", Instant.now()),
            DashboardMetric("Atemfrequenz", "14 / min", "Quelle: Test", Instant.now()),
            DashboardMetric("Schritte (Tageszähler)", "136", "Quelle: Test", Instant.now()),
            DashboardMetric("Schrittziel", "10000", ""),
        )
        try {
            DashboardTileBatchDiagnostics.reset()
            ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
                val view = DashboardOverviewView(ctx)
                scenario.onActivity { activity ->
                    val frame = FrameLayout(activity)
                    frame.addView(view)
                    activity.setContentView(frame)
                    view.render(metrics)
                }
                waitForTag(view, "tile_today_stats_Herzfrequenz")
                assertEquals("one render must issue one batch read", 1L, DashboardTileBatchDiagnostics.batchCalls())
                assertTrue("all visible numeric tiles must be in that batch",
                    DashboardTileBatchDiagnostics.lastBatchSize >= 5)
                assertEquals("one shared database session", 1, DashboardTileBatchDiagnostics.lastDatabaseSessions)
            }
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }

    @Test
    fun mainThreadConfigSaveIsImmediateAndPersistedWithoutCommitContract() {
        val ctx = isolated("b13-save")
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val entries = listOf(DashboardLayout.Entry(DashboardTileCatalog.HEART, favorite = true))
            val configs = mapOf(DashboardTileCatalog.HEART to setOf(DashboardTileFeature.WEEK_AVG))
            var result = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                result = DashboardTilePreferences.save(ctx, entries, configs)
            }
            assertTrue(result)
            assertEquals(configs, DashboardTilePreferences.readConfigs(ctx))
            val restored = DashboardTilePreferences.readLayout(ctx, listOf(DashboardTileCatalog.HEART))
            assertEquals(1, restored.size)
            assertEquals(DashboardTileCatalog.HEART, restored.single().key)
            assertTrue(restored.single().favorite)
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }

    @Test
    fun batchAndPerTileReadOrientationOnIdenticalSyntheticFixture() {
        val ctx = isolated("b14-orientation")
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val now = Instant.now()
        val prefs = ctx.getSharedPreferences(DashboardTilePreferences.STORE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val specs = listOf(
            Triple(6, "bpm", DashboardMeasurement.PULSE),
            Triple(6, "resting_bpm", DashboardMeasurement.RESTING_PULSE),
            Triple(19, "spo2_percent", DashboardMeasurement.OXYGEN),
            Triple(13, "stress", DashboardMeasurement.STRESS),
            Triple(21, "breaths_per_min", DashboardMeasurement.RESPIRATION),
        )
        try {
            CirqaDatabase(ctx).use { db ->
                for ((service, key, _) in specs) {
                    for (offset in 1L..6L) {
                        val at = today.minusDays(offset).atTime(10, 0).atZone(zone).toInstant()
                        check(db.insertLine(line(service, key, 60L + offset, at)))
                    }
                    repeat(3) { i ->
                        val at = now.minusSeconds(600L - i * 120L)
                        check(db.insertLine(line(service, key, 65L + i, at)))
                    }
                }
            }
            val items = specs.map { (_, _, measurement) ->
                val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(measurement))!!
                DashboardTileBatchItem(
                    descriptor.id, descriptor, measurement,
                    DashboardMetric(measurement.title, "70", "Quelle: Test", now),
                    setOf(DashboardTileFeature.TODAY_AVG, DashboardTileFeature.WEEK_AVG),
                )
            }
            val oldTimes = ArrayList<Double>()
            val newTimes = ArrayList<Double>()
            repeat(3) {
                val oldStart = System.nanoTime()
                for ((_, _, measurement) in specs) {
                    TileInsightReader(ctx).read(measurement, zone, now)
                    DashboardPeriodReader(ctx).read(measurement, zone, today, 60, now)
                }
                oldTimes += (System.nanoTime() - oldStart) / 1_000_000.0
                val newStart = System.nanoTime()
                val result = DatabaseDashboardTileBatchReadPort(ctx).read(items, now, zone, null)
                assertEquals(items.size, result.size)
                newTimes += (System.nanoTime() - newStart) / 1_000_000.0
            }
            println(
                "DASHBOARD_BATCH_ORIENTATION tiles=${items.size} " +
                    "oldPerTileMedianMs=${"%.2f".format(Locale.ROOT, oldTimes.sorted()[1])} " +
                    "newBatchMedianMs=${"%.2f".format(Locale.ROOT, newTimes.sorted()[1])}",
            )
        } finally {
            prefs.edit().clear().commit()
            ctx.cleanup()
        }
    }
}

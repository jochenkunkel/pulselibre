package de.pulselibre.gamification

import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppPalette
import de.pulselibre.MainActivity
import de.pulselibre.StepGoalSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * G8.6 visual acceptance evidence: exports real PNG screenshots of rendered app views and share posters from the
 * API-35 emulator. Synthetic data only; PNGs are written to the app's files dir and collected by CI via run-as.
 */
@RunWith(AndroidJUnit4::class)
class GamificationScreenshotsInstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val zone = ZoneId.of("UTC")
    private lateinit var today: LocalDate
    private var nowMs: Long = 0L
    private lateinit var deContext: Context
    private var oldLanguage: String? = null
    private var oldLanguagePresent = false

    @Before fun setUp() {
        today = LocalDate.now(zone)
        nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val config = Configuration(base.resources.configuration).apply { setLocale(Locale.GERMAN) }
        deContext = base.createConfigurationContext(config)
        val prefs = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        oldLanguagePresent = prefs.contains("language")
        oldLanguage = prefs.getString("language", null)
        prefs.edit().putString("language", "de").commit()
        ChallengesActivity.controllerFactoryForTest = null
        StreakDetailActivity.controllerFactoryForTest = null
        screenshotDir().apply { mkdirs(); listFiles { file -> file.name.endsWith(".png") }?.forEach { it.delete() } }
        clearPublicScreenshots()
    }

    @After fun tearDown() {
        ChallengesActivity.controllerFactoryForTest = null
        StreakDetailActivity.controllerFactoryForTest = null
        val prefs = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (oldLanguagePresent) putString("language", oldLanguage) else remove("language")
        }.commit()
    }

    private fun screenshotDir(): File =
        File(base.filesDir, "gamification_screenshots").apply { mkdirs() }

    private fun publicRelativePath(): String =
        Environment.DIRECTORY_DOWNLOADS + "/PulseLibreGamificationScreenshots"

    private fun clearPublicScreenshots() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            base.contentResolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf(publicRelativePath() + "/%"),
            )
        } catch (_: Exception) {
            // Cleanup of stale public copies is best effort; the test itself asserts every new PNG.
        }
    }

    private fun publishPublicCopy(name: String, file: File) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val mime = if (name.endsWith(".png")) "image/png" else "text/plain"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, publicRelativePath())
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = base.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw AssertionError("could not create public screenshot entry $name")
        base.contentResolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        } ?: throw AssertionError("could not open public screenshot stream $name")
        base.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    }

    private fun savePng(name: String, bitmap: Bitmap) {
        val file = File(screenshotDir(), name)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue("PNG screenshot was not written: ${file.absolutePath}", file.length() > 1_000)
        assertTrue("PNG signature missing for $name", file.readBytes().take(4).toByteArray().contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        publishPublicCopy(name, file)
    }

    private fun findTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findTag(root.getChildAt(i), tag)?.let { return it }
        return null
    }

    private fun findScroll(root: View): ScrollView? {
        if (root is ScrollView) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findScroll(root.getChildAt(i))?.let { return it }
        return null
    }

    private fun waitForTag(scenario: ActivityScenario<*>, tag: String, timeoutMs: Long = 15_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found = false
            try {
                scenario.onActivity { activity -> found = findTag(activity.window.decorView, tag) != null }
            } catch (_: Exception) { }
            if (found) return true
            Thread.sleep(50)
        }
        return false
    }

    private fun waitForLaidOut(scenario: ActivityScenario<*>, timeoutMs: Long = 5_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var ready = false
            try {
                scenario.onActivity { activity ->
                    val view = activity.window.decorView
                    ready = view.width > 0 && view.height > 0
                }
            } catch (_: Exception) { }
            if (ready) return
            Thread.sleep(50)
        }
        throw AssertionError("activity window was not laid out within ${timeoutMs}ms")
    }

    private fun capture(scenario: ActivityScenario<*>, name: String) {
        waitForLaidOut(scenario)
        var bitmap: Bitmap? = null
        scenario.onActivity { activity ->
            val view = activity.window.decorView
            val width = view.width.coerceAtLeast(1)
            val height = view.height.coerceAtLeast(1)
            val shot = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(shot))
            bitmap = shot
        }
        savePng(name, requireNotNull(bitmap))
    }

    private fun renderOnMain(render: () -> Bitmap): Bitmap {
        var bitmap: Bitmap? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { bitmap = render() }
        return requireNotNull(bitmap)
    }

    private fun activity(dayOffset: Long, sport: Int, index: Int) = ActivityRecord(
        sourceDeviceId = "shot-band",
        sourceRecordId = "shot-$index",
        sportId = sport,
        startedAtMs = today.minusDays(dayOffset).atTime(8, 0).atZone(zone).toInstant().toEpochMilli(),
        durationSeconds = 1_800.0,
        distanceMeters = 5_000.0,
        elapsedSeconds = 2_000.0,
    )

    private fun challengeEvaluation(runs: Int, hikes: Int, id: String): ChallengeEvaluation {
        val template = ChallengeCatalog.byNumber(91)!!.rule
        val rule = template.copy(
            ruleId = id,
            period = PeriodSpec.custom(today.minusDays(20), today.plusDays(1)),
            medals = MedalSpec(1.0, 1.25, 1.5),
        )
        val snapshot = (ChallengeSnapshots.accept(rule, today, zone, nowMs, id) as AcceptanceResult.Accepted).snapshot
        val activities = ArrayList<ActivityRecord>()
        var index = 0
        repeat(runs) { activities += activity(15L - it, SportIds.RUNNING, index++) }
        repeat(hikes) { activities += activity(10L - it, SportIds.HIKING, index++) }
        return ChallengeEngine.evaluate(snapshot, ChallengeData(activities), nowMs)
    }

    private fun saveSharePosters() {
        val tiers = listOf(
            Triple("share_challenge_bronze_combined.png", challengeEvaluation(2, 3, "shot-bronze"), MedalTier.BRONZE),
            Triple("share_challenge_silver_combined.png", challengeEvaluation(3, 4, "shot-silver"), MedalTier.SILVER),
            Triple("share_challenge_gold_combined.png", challengeEvaluation(4, 6, "shot-gold"), MedalTier.GOLD),
        )
        for ((name, evaluation, expectedTier) in tiers) {
            assertTrue("synthetic evaluation must reach $expectedTier, got ${evaluation.medal}", evaluation.medal == expectedTier)
            val content = GamificationFormatting.challengeShareContent(deContext, evaluation)
            savePng(name, renderOnMain { GamificationShareImage.renderChallenge(deContext, content) })
        }

        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(2000))
        val observations370 = (0 until 370).map { offset ->
            StreakObservation(today.minusDays(offset.toLong()), 12_000.0, DayCompleteness.COMPLETE, "shot", "s$offset")
        }
        val eval370 = StreakEngine.evaluate(history, StreakData(observations370), today)
        val content370 = GamificationFormatting.streakShareContent(deContext, eval370, history)
        savePng("share_streak_370_days.png", renderOnMain { GamificationShareImage.renderStreak(deContext, content370) })

        val historicalEnd = LocalDate.of(2024, 12, 31)
        val observations730 = (0 until 730).map { offset ->
            StreakObservation(historicalEnd.minusDays(offset.toLong()), 12_000.0, DayCompleteness.COMPLETE, "shot", "h$offset")
        }
        val eval730 = StreakEngine.evaluate(history, StreakData(observations730), today)
        val recordContent = GamificationFormatting.streakShareContent(deContext, eval730, history, forceHistoricalRecord = true)
        savePng("share_streak_historical_record_730_days.png", renderOnMain { GamificationShareImage.renderStreak(deContext, recordContent) })

        // Four-digit streak with app-language grouping (e.g. 1.000 in German while the system locale differs).
        val observations1000 = (0 until 1000).map { offset ->
            StreakObservation(today.minusDays(offset.toLong()), 12_000.0, DayCompleteness.COMPLETE, "shot", "k$offset")
        }
        val eval1000 = StreakEngine.evaluate(history, StreakData(observations1000), today)
        val content1000 = GamificationFormatting.streakShareContent(deContext, eval1000, history)
        assertTrue("four-digit streak must be formatted in the app language", content1000.heroNumber == NumberFormat.getIntegerInstance(Locale.GERMAN).format(1000))
        savePng("share_streak_1000_days.png", renderOnMain { GamificationShareImage.renderStreak(deContext, content1000) })

        val observations2001 = (0 until 2001).map { offset ->
            StreakObservation(today.minusDays(offset.toLong()), 12_000.0, DayCompleteness.COMPLETE, "shot", "m$offset")
        }
        val eval2001 = StreakEngine.evaluate(history, StreakData(observations2001), today)
        val content2001 = GamificationFormatting.streakShareContent(deContext, eval2001, history)
        assertEquals(NumberFormat.getIntegerInstance(Locale.GERMAN).format(2001), content2001.heroNumber)
        savePng("share_streak_2001_days.png", renderOnMain { GamificationShareImage.renderStreak(deContext, content2001) })

        val retroactive = StreakEngine.evaluate(history, StreakData(observations370), today, retroactiveFixedGoal = 12_000.0)
        val retroactiveContent = GamificationFormatting.streakShareContent(deContext, retroactive, history)
        assertTrue("retroactive share must carry an explicit qualifier", !retroactiveContent.qualifierText.isNullOrBlank())
        savePng("share_streak_retroactive_370_days.png", renderOnMain {
            GamificationShareImage.renderStreak(deContext, retroactiveContent)
        })

        val paused = StreakEngine.evaluate(history, StreakData(observations370), today, pauseDates = setOf(today.minusDays(20)))
        val pausedContent = GamificationFormatting.streakShareContent(deContext, paused, history)
        assertTrue("pause must be disclosed in the share card", !pausedContent.qualifierText.isNullOrBlank())
        savePng("share_streak_with_pause.png", renderOnMain {
            GamificationShareImage.renderStreak(deContext, pausedContent)
        })

        val unknownEvaluation = StreakEngine.evaluate(
            history,
            StreakData(listOf(StreakObservation(today, 20_000.0, DayCompleteness.UNKNOWN, "shot", "unknown"))),
            today,
        )
        val unknownContent = GamificationFormatting.streakShareContent(deContext, unknownEvaluation, history)
        assertEquals(NumberFormat.getIntegerInstance(Locale.GERMAN).format(0), unknownContent.heroNumber)
        assertTrue("unknown measurement must not be shared as an achieved record", !unknownContent.qualifierText.isNullOrBlank())
        savePng("share_streak_unknown_measurement.png", renderOnMain {
            GamificationShareImage.renderStreak(deContext, unknownContent)
        })

        // Long localized challenge title in the selected app language (French), independent of system locale.
        val frenchConfig = Configuration(base.resources.configuration).apply { setLocale(Locale.FRENCH) }
        val frContext = base.createConfigurationContext(frenchConfig)
        val longRule = ChallengeCatalog.byNumber(100)!!.rule
        val longSnapshot = (ChallengeSnapshots.accept(longRule, today, zone, nowMs, "shot-long-fr") as AcceptanceResult.Accepted).snapshot
        val longContent = GamificationFormatting.challengeShareContent(frContext, ChallengeEngine.evaluate(longSnapshot, ChallengeData.EMPTY, nowMs))
        assertTrue("long localized title missing", longContent.title.contains("randonnée"))
        savePng("share_challenge_long_title_fr.png", renderOnMain { GamificationShareImage.renderChallenge(frContext, longContent) })

        val milestone365 = eval370.milestones.first { it.days == 365 }
        val milestoneContent = GamificationFormatting.milestoneShareContent(deContext, eval370, history, milestone365)
        assertTrue(milestoneContent != null)
        savePng("share_streak_milestone_365_days.png", renderOnMain { GamificationShareImage.renderStreak(deContext, milestoneContent!!) })
        val milestone730 = eval730.milestones.first { it.days == 730 }
        val milestone730Content = GamificationFormatting.milestoneShareContent(deContext, eval730, history, milestone730)
        assertTrue(milestone730Content != null)
        savePng("share_streak_milestone_730_days.png", renderOnMain { GamificationShareImage.renderStreak(deContext, milestone730Content!!) })
    }

    private fun saveChallengeOverviewScreenshot(tier: String, runs: Int, hikes: Int) {
        val context = GamificationTestContext(base)
        try {
            val store = GamificationStore(context)
            val template = ChallengeCatalog.byNumber(91)!!.rule
            val rule = template.copy(
                ruleId = "shot-overview-$tier",
                period = PeriodSpec.custom(today.minusDays(20), today.plusDays(1)),
                medals = MedalSpec(1.0, 1.25, 1.5),
            )
            val snapshot = (ChallengeSnapshots.accept(rule, today, zone, nowMs, rule.ruleId) as AcceptanceResult.Accepted).snapshot
            assertTrue(store.save(GamificationState(instances = listOf(ChallengeInstance(snapshot, ChallengeInstanceState.ACTIVE, nowMs)))))
            val activities = ArrayList<ActivityRecord>()
            var index = 0
            repeat(runs) { activities += activity(15L - it, SportIds.RUNNING, index++) }
            repeat(hikes) { activities += activity(10L - it, SportIds.HIKING, index++) }
            val port = FakeGamificationReadPort(GamificationSourceData(activities = activities))
            val controller = GamificationController(store, port, { zone }, { nowMs })
            ChallengesActivity.controllerFactoryForTest = { controller }
            val scenario = ActivityScenario.launch(ChallengesActivity::class.java)
            try {
                assertTrue(waitForTag(scenario, "challenge_card_${snapshot.instanceId}"))
                Thread.sleep(250)
                capture(scenario, "screen_challenge_${tier}_overview.png")
            } finally {
                scenario.close()
            }
        } finally {
            ChallengesActivity.controllerFactoryForTest = null
            context.clear()
        }
    }

    private fun saveCatalogAndStreakScreenshots() {
        val catalogContext = GamificationTestContext(base)
        try {
            val store = GamificationStore(catalogContext)
            val port = FakeGamificationReadPort(GamificationSourceData())
            ChallengesActivity.controllerFactoryForTest = { GamificationController(store, port, { zone }, { nowMs }) }
            val scenario = ActivityScenario.launch(ChallengesActivity::class.java)
            try {
                assertTrue(waitForTag(scenario, "challenge_tab_catalog"))
                scenario.onActivity { activity -> findTag(activity.window.decorView, "challenge_tab_catalog")!!.performClick() }
                assertTrue(waitForTag(scenario, "catalog_91"))
                Thread.sleep(250)
                capture(scenario, "screen_challenges_catalog_preview.png")
            } finally {
                scenario.close()
            }
        } finally {
            ChallengesActivity.controllerFactoryForTest = null
            catalogContext.clear()
        }

        val streakContext = GamificationTestContext(base)
        try {
            val store = GamificationStore(streakContext)
            val values = HashMap<LocalDate, Double>()
            val historicalEnd = LocalDate.of(2025, 6, 30)
            for (offset in 0 until 730) values[historicalEnd.minusDays(offset.toLong())] = 12_000.0
            for (offset in 0 until 370) values[today.minusDays(offset.toLong())] = 12_000.0
            val port = FakeGamificationReadPort(GamificationSourceData(
                dailySteps = values.mapValues { (day, value) ->
                    GamificationDailyValue(value, if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
                },
                dailyStepGoals = values.mapValues { DailyStepGoalInfo(deviceDynamicSteps = 12_000) },
            ))
            assertTrue(store.save(GamificationState(
                preferences = StreakPreferences(
                    enabledMetrics = setOf(StreakMetric.STEPS),
                    histories = mapOf(StreakMetric.STEPS to StreakGoalHistory.of(
                        StreakGoalSettings.stepsFixed(12_000), today.minusDays(2000),
                    )),
                ),
            )))
            StreakDetailActivity.controllerFactoryForTest = {
                GamificationController(store, port, { zone }, { nowMs })
            }
            val scenario = ActivityScenario.launch(StreakDetailActivity::class.java)
            try {
                assertTrue(waitForTag(scenario, "streak_history_steps"))
                Thread.sleep(250)
                capture(scenario, "screen_streak_detail.png")
                scenario.onActivity { activity ->
                    findScroll(activity.window.decorView)?.fullScroll(View.FOCUS_DOWN)
                }
                Thread.sleep(250)
                capture(scenario, "screen_streak_detail_history.png")
            } finally {
                scenario.close()
            }
        } finally {
            StreakDetailActivity.controllerFactoryForTest = null
            streakContext.clear()
        }
    }

    private fun configuredContext(language: String, uiMode: Int? = null, fontScale: Float = 1f): Context {
        val config = Configuration(base.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(language))
            if (uiMode != null) {
                this.uiMode = (this.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or uiMode
            }
            this.fontScale = fontScale
        }
        return base.createConfigurationContext(config)
    }

    private fun waitForText(scenario: ActivityScenario<*>, tag: String, expected: String, timeoutMs: Long = 15_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found = ""
            try {
                scenario.onActivity { activity ->
                    found = findTag(activity.window.decorView, tag)?.let { (it as? TextView)?.text?.toString() } ?: ""
                }
            } catch (_: Exception) { }
            if (found == expected) return true
            Thread.sleep(50)
        }
        return false
    }

    private fun saveHomeStreakScreenshot(
        name: String,
        language: String = "de",
        uiMode: Int? = null,
        fontScale: Float = 1f,
        days: Int = 370,
        contentWidthDp: Int? = null,
        customStepValues: Map<LocalDate, GamificationDailyValue>? = null,
        goalSettings: StreakGoalSettings = StreakGoalSettings.stepsFixed(12_000),
        pausedDays: Set<LocalDate> = emptySet(),
        expectedNumber: String? = null,
    ) {
        val ctx = GamificationTestContext(base)
        try {
            val viewContext = configuredContext(language, uiMode, fontScale)
            val store = GamificationStore(ctx)
            val values = customStepValues ?: (0 until days).associate { offset ->
                val day = today.minusDays(offset.toLong())
                day to GamificationDailyValue(12_000.0, if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
            }
            val port = FakeGamificationReadPort(GamificationSourceData(dailySteps = values))
            val controller = GamificationController(store, port, { zone }, { nowMs })
            assertTrue(controller.configureStreakGoal(
                StreakMetric.STEPS, true, goalSettings, effectiveFrom = today.minusDays(2_000),
            ) is GamificationOutcome.Success)
            for (pausedDay in pausedDays) {
                assertTrue("pause must save for $pausedDay", controller.setPaused(pausedDay, true) is GamificationOutcome.Success)
            }
            StreakDetailActivity.controllerFactoryForTest = { controller }
            val scenario = ActivityScenario.launch(StreakDetailActivity::class.java)
            try {
                scenario.onActivity { activity ->
                    val container = FrameLayout(activity).apply {
                        setBackgroundColor(AppPalette.of(viewContext).background)
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    }
                    val card = StreakSummaryView(viewContext, controller)
                    container.addView(card, FrameLayout.LayoutParams(
                        contentWidthDp?.let { (it * viewContext.resources.displayMetrics.density).toInt() }
                            ?: ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        leftMargin = (16 * viewContext.resources.displayMetrics.density).toInt()
                        rightMargin = (16 * viewContext.resources.displayMetrics.density).toInt()
                        topMargin = (16 * viewContext.resources.displayMetrics.density).toInt()
                    })
                    val palette = AppPalette.of(viewContext)
                    activity.window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(palette.background))
                    activity.window.decorView.setBackgroundColor(palette.background)
                    @Suppress("DEPRECATION")
                    activity.window.navigationBarColor = palette.background
                    activity.setContentView(container)
                    card.refresh()
                }
                if (expectedNumber != null) {
                    assertTrue("home streak card did not render $expectedNumber", waitForText(scenario, "streak_summary_number", expectedNumber))
                } else if (customStepValues == null) {
                    assertTrue("home streak card did not render $days days", waitForText(scenario, "streak_summary_number", GamificationFormatting.integer(viewContext, days.toLong())))
                } else {
                    val deadline = System.currentTimeMillis() + 15_000
                    var rendered = false
                    while (System.currentTimeMillis() < deadline && !rendered) {
                        scenario.onActivity { activity ->
                            val text = findTag(activity.window.decorView, "streak_summary_number")?.let { (it as? TextView)?.text?.toString() }.orEmpty()
                            rendered = text.isNotBlank() && text != "–"
                        }
                        if (!rendered) Thread.sleep(50)
                    }
                    assertTrue("custom home streak card did not render", rendered)
                }
                Thread.sleep(250)
                capture(scenario, name)
            } finally {
                scenario.close()
                StreakDetailActivity.controllerFactoryForTest = null
            }
        } finally {
            StreakDetailActivity.controllerFactoryForTest = null
            ctx.clear()
        }
    }

    private fun saveMainActivityOverviewScreenshot(name: String) {
        val ctx = GamificationTestContext(base)
        val prefs = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        val previousLanguage = prefs.getString("language", null)
        try {
            prefs.edit().putString("language", "de").commit()
            val store = GamificationStore(ctx)
            val values = (0 until 370).associate { offset ->
                val day = today.minusDays(offset.toLong())
                day to GamificationDailyValue(12_000.0, if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
            }
            val controller = GamificationController(
                store, FakeGamificationReadPort(GamificationSourceData(dailySteps = values)), { zone }, { nowMs },
            )
            assertTrue(controller.configureStreakGoal(
                StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(2_000),
            ) is GamificationOutcome.Success)
            MainActivity.streakControllerFactoryForTest = { controller }
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                assertTrue("MainActivity streak card did not render 370", waitForText(scenario, "streak_summary_number", "370"))
                Thread.sleep(350)
                capture(scenario, name)
            } finally {
                scenario.close()
                MainActivity.streakControllerFactoryForTest = null
            }
        } finally {
            MainActivity.streakControllerFactoryForTest = null
            prefs.edit().apply {
                if (previousLanguage != null) putString("language", previousLanguage) else remove("language")
            }.commit()
            ctx.clear()
        }
    }

    private fun saveSettingsScreenshot(name: String) {
        val ctx = GamificationTestContext(base)
        val oldCap = StepGoalSettings.dynamicCap(base)
        try {
            val store = GamificationStore(ctx)
            val port = FakeGamificationReadPort(GamificationSourceData())
            val controller = GamificationController(store, port, { zone }, { nowMs })
            assertTrue(controller.configureStreakGoal(
                StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(30),
            ) is GamificationOutcome.Success)
            assertTrue(StepGoalSettings.saveDynamicCap(base, 10_000))
            GamificationSettingsDialog.controllerFactoryForTest = { controller }
            ChallengesActivity.controllerFactoryForTest = { controller }
            val scenario = ActivityScenario.launch(ChallengesActivity::class.java)
            try {
                assertTrue(waitForTag(scenario, "challenge_tab_overview"))
                var dialog: android.app.Dialog? = null
                scenario.onActivity { activity ->
                    dialog = GamificationSettingsDialog.show(activity)
                }
                val shown = requireNotNull(dialog)
                val deadline = System.currentTimeMillis() + 10_000
                while (System.currentTimeMillis() < deadline) {
                    if (shown.isShowing && shown.window?.decorView?.width ?: 0 > 0 && shown.window?.decorView?.height ?: 0 > 0) break
                    Thread.sleep(50)
                }
                val decor = shown.window!!.decorView
                assertTrue("settings dialog must be laid out", decor.width > 0 && decor.height > 0)
                // Both independent controls must be visible in fixed-streak mode.
                val fixed = decor.findViewWithTag<View>("settings_gm_fixed_steps")
                val cap = decor.findViewWithTag<View>("settings_gm_dynamic_cap")
                assertTrue("fixed streak goal field must be visible", fixed != null && fixed.visibility == View.VISIBLE)
                assertTrue("dynamic cap field must stay visible independently", cap != null && cap.visibility == View.VISIBLE)
                val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.drawColor(AppPalette.of(decor.context).background)
                decor.draw(canvas)
                savePng(name, bitmap)
                scenario.onActivity { shown.dismiss() }
            } finally {
                scenario.close()
                ChallengesActivity.controllerFactoryForTest = null
                GamificationSettingsDialog.controllerFactoryForTest = null
            }
        } finally {
            StepGoalSettings.saveDynamicCap(base, oldCap)
            GamificationSettingsDialog.controllerFactoryForTest = null
            ChallengesActivity.controllerFactoryForTest = null
            ctx.clear()
        }
    }

    private fun saveCombinedAndLongTitleScreenshots() {
        // Real overview screen with three AND-combined goals (template 100).
        val ctx = GamificationTestContext(base)
        try {
            val store = GamificationStore(ctx)
            val template = ChallengeCatalog.byNumber(100)!!.rule
            val rule = template.copy(ruleId = "shot-combined-multi", period = PeriodSpec.custom(today.minusDays(20), today.plusDays(1)), medals = MedalSpec(1.0, 1.25, 1.5))
            val snapshot = (ChallengeSnapshots.accept(rule, today, zone, nowMs, rule.ruleId) as AcceptanceResult.Accepted).snapshot
            assertTrue(store.save(GamificationState(instances = listOf(ChallengeInstance(snapshot, ChallengeInstanceState.ACTIVE, nowMs)))))
            val activities = ArrayList<ActivityRecord>()
            var index = 0
            for (sport in listOf(SportIds.RUNNING, SportIds.HIKING, SportIds.CYCLING)) repeat(2) {
                activities += activity(12L - index, sport, index++)
            }
            val controller = GamificationController(store, FakeGamificationReadPort(GamificationSourceData(activities = activities)), { zone }, { nowMs })
            ChallengesActivity.controllerFactoryForTest = { controller }
            val scenario = ActivityScenario.launch(ChallengesActivity::class.java)
            try {
                assertTrue(waitForTag(scenario, "challenge_card_${snapshot.instanceId}"))
                Thread.sleep(250)
                capture(scenario, "screen_challenge_combined_multi_goal.png")
            } finally {
                scenario.close()
            }
        } finally {
            ChallengesActivity.controllerFactoryForTest = null
            ctx.clear()
        }

        // Long localized title in French (selected app language, system locale remains different).
        val prefs = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        val oldLanguage = prefs.getString("language", null)
        prefs.edit().putString("language", "fr").commit()
        val longCtx = GamificationTestContext(base)
        try {
            val store = GamificationStore(longCtx)
            val template = ChallengeCatalog.byNumber(100)!!.rule
            val snapshot = (ChallengeSnapshots.accept(template, today, zone, nowMs, "shot-fr-long") as AcceptanceResult.Accepted).snapshot
            assertTrue(store.save(GamificationState(instances = listOf(ChallengeInstance(snapshot, ChallengeInstanceState.ACTIVE, nowMs)))))
            val controller = GamificationController(store, FakeGamificationReadPort(GamificationSourceData()), { zone }, { nowMs })
            ChallengesActivity.controllerFactoryForTest = { controller }
            val scenario = ActivityScenario.launch(ChallengesActivity::class.java)
            try {
                assertTrue(waitForTag(scenario, "challenge_card_${snapshot.instanceId}"))
                Thread.sleep(250)
                capture(scenario, "screen_challenge_long_title_fr.png")
            } finally {
                scenario.close()
            }
        } finally {
            ChallengesActivity.controllerFactoryForTest = null
            prefs.edit().apply { if (oldLanguage != null) putString("language", oldLanguage) else remove("language") }.commit()
            longCtx.clear()
        }
    }

    @Test fun exportRealPngScreenshotsForAcceptance() {
        saveSharePosters()
        saveChallengeOverviewScreenshot("bronze", 2, 3)
        saveChallengeOverviewScreenshot("silver", 3, 4)
        saveChallengeOverviewScreenshot("gold", 4, 6)
        saveCatalogAndStreakScreenshots()
        saveCombinedAndLongTitleScreenshots()
        saveHomeStreakScreenshot("screen_home_streak_card.png", language = "de", days = 370)
        saveHomeStreakScreenshot("screen_home_streak_card_light.png", language = "de", uiMode = Configuration.UI_MODE_NIGHT_NO, days = 370)
        saveHomeStreakScreenshot("screen_home_streak_card_dark.png", language = "de", uiMode = Configuration.UI_MODE_NIGHT_YES, days = 370)
        saveHomeStreakScreenshot("screen_home_streak_card_large_font.png", language = "de", fontScale = 1.35f, days = 370)
        saveHomeStreakScreenshot("screen_home_streak_card_small_display.png", language = "de", contentWidthDp = 288, days = 370)
        saveHomeStreakScreenshot("screen_home_streak_card_four_digits.png", language = "de", days = 1000)
        // #1438 representative state matrix (synthetic values; no health/hardware claim).
        saveHomeStreakScreenshot(
            "screen_home_streak_today_open.png", language = "de",
            customStepValues = (0 until 7).associate { offset ->
                val day = today.minusDays(offset.toLong())
                day to GamificationDailyValue(
                    if (offset == 0) 6_400.0 else 13_000.0,
                    if (offset == 0) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE,
                )
            },
            expectedNumber = "6",
        )
        saveHomeStreakScreenshot(
            "screen_home_streak_over_goal.png", language = "de",
            customStepValues = (0 until 7).associate { offset ->
                val day = today.minusDays(offset.toLong())
                day to GamificationDailyValue(15_250.0, if (offset == 0) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
            },
            expectedNumber = "7",
        )
        saveHomeStreakScreenshot(
            "screen_home_streak_unknown.png", language = "de",
            customStepValues = mapOf(
                today to GamificationDailyValue(null, DayCompleteness.UNKNOWN),
                today.minusDays(1) to GamificationDailyValue(13_000.0, DayCompleteness.COMPLETE),
            ),
        )
        saveHomeStreakScreenshot(
            "screen_home_streak_paused.png", language = "de",
            customStepValues = (0 until 7).associate { offset ->
                val day = today.minusDays(offset.toLong())
                day to GamificationDailyValue(13_000.0, if (offset == 0) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
            },
            pausedDays = setOf(today.minusDays(2)),
        )
        saveHomeStreakScreenshot(
            "screen_home_streak_missing_goal.png", language = "de",
            customStepValues = mapOf(today to GamificationDailyValue(13_000.0, DayCompleteness.PARTIAL)),
            goalSettings = StreakGoalSettings.stepsDynamic(15_000),
        )
        saveHomeStreakScreenshot(
            "screen_home_streak_one_day.png", language = "de",
            customStepValues = mapOf(today to GamificationDailyValue(13_000.0, DayCompleteness.PARTIAL)),
            expectedNumber = "1",
        )
        saveHomeStreakScreenshot("screen_home_streak_card_en.png", language = "en", days = 370)
        saveHomeStreakScreenshot("screen_home_streak_card_es.png", language = "es", days = 370)
        saveHomeStreakScreenshot("screen_home_streak_card_fr.png", language = "fr", days = 370)
        saveHomeStreakScreenshot(
            "screen_home_streak_one_day_fr.png", language = "fr",
            customStepValues = mapOf(today to GamificationDailyValue(13_000.0, DayCompleteness.PARTIAL)),
            expectedNumber = "1",
        )
        saveHomeStreakScreenshot(
            "screen_home_streak_zero_fr.png", language = "fr",
            customStepValues = mapOf(today to GamificationDailyValue(0.0, DayCompleteness.PARTIAL)),
            expectedNumber = "0",
        )
        saveMainActivityOverviewScreenshot("screen_home_streak_main_activity_de.png")
        saveSettingsScreenshot("screen_settings_dynamic_cap_fixed_goal.png")
        val files = screenshotDir().listFiles { file -> file.name.endsWith(".png") }.orEmpty().map { it.name }.sorted()
        val expected = listOf(
            "screen_challenges_catalog_preview.png",
            "screen_challenge_bronze_overview.png",
            "screen_challenge_silver_overview.png",
            "screen_challenge_gold_overview.png",
            "screen_challenge_combined_multi_goal.png",
            "screen_challenge_long_title_fr.png",
            "screen_streak_detail.png",
            "screen_streak_detail_history.png",
            "screen_home_streak_card.png",
            "screen_home_streak_card_light.png",
            "screen_home_streak_card_dark.png",
            "screen_home_streak_card_large_font.png",
            "screen_home_streak_card_small_display.png",
            "screen_home_streak_card_four_digits.png",
            "screen_home_streak_today_open.png",
            "screen_home_streak_over_goal.png",
            "screen_home_streak_unknown.png",
            "screen_home_streak_paused.png",
            "screen_home_streak_missing_goal.png",
            "screen_home_streak_one_day.png",
            "screen_home_streak_card_en.png",
            "screen_home_streak_card_es.png",
            "screen_home_streak_card_fr.png",
            "screen_home_streak_one_day_fr.png",
            "screen_home_streak_zero_fr.png",
            "screen_home_streak_main_activity_de.png",
            "screen_settings_dynamic_cap_fixed_goal.png",
            "share_challenge_bronze_combined.png",
            "share_challenge_silver_combined.png",
            "share_challenge_gold_combined.png",
            "share_challenge_long_title_fr.png",
            "share_streak_370_days.png",
            "share_streak_1000_days.png",
            "share_streak_2001_days.png",
            "share_streak_retroactive_370_days.png",
            "share_streak_with_pause.png",
            "share_streak_unknown_measurement.png",
            "share_streak_historical_record_730_days.png",
            "share_streak_milestone_365_days.png",
            "share_streak_milestone_730_days.png",
        )
        assertTrue("missing screenshots: ${expected - files.toSet()}", files.containsAll(expected))
        File(screenshotDir(), "manifest.txt").writeText(
            buildString {
                appendLine("G8.10 synthetic acceptance screenshots (API-35 emulator)")
                appendLine("light/dark/font-scale/languages are synthetic app-language checks; no health or hardware claim")
                expected.forEach { appendLine("$it") }
            }
        )
        publishPublicCopy("manifest.txt", File(screenshotDir(), "manifest.txt"))
    }
}

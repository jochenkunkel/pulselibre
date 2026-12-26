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
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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

    @Test fun exportRealPngScreenshotsForAcceptance() {
        saveSharePosters()
        saveChallengeOverviewScreenshot("bronze", 2, 3)
        saveChallengeOverviewScreenshot("silver", 3, 4)
        saveChallengeOverviewScreenshot("gold", 4, 6)
        saveCatalogAndStreakScreenshots()
        val files = screenshotDir().listFiles { file -> file.name.endsWith(".png") }.orEmpty().map { it.name }.sorted()
        val expected = listOf(
            "screen_challenges_catalog_preview.png",
            "screen_challenge_bronze_overview.png",
            "screen_challenge_silver_overview.png",
            "screen_challenge_gold_overview.png",
            "screen_streak_detail.png",
            "screen_streak_detail_history.png",
            "share_challenge_bronze_combined.png",
            "share_challenge_silver_combined.png",
            "share_challenge_gold_combined.png",
            "share_streak_370_days.png",
            "share_streak_historical_record_730_days.png",
            "share_streak_milestone_365_days.png",
            "share_streak_milestone_730_days.png",
        )
        assertTrue("missing screenshots: ${expected - files.toSet()}", files.containsAll(expected))
        File(screenshotDir(), "manifest.txt").writeText(
            buildString {
                appendLine("G8.6 synthetic acceptance screenshots (API-35 emulator)")
                expected.forEach { appendLine("$it") }
            }
        )
        publishPublicCopy("manifest.txt", File(screenshotDir(), "manifest.txt"))
    }
}

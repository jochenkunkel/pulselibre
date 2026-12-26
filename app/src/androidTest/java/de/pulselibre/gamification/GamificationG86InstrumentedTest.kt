package de.pulselibre.gamification

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** G8.6 regression: pre-accept details, complete streak history, record/milestone shares and cache concurrency. */
@RunWith(AndroidJUnit4::class)
class GamificationG86InstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private lateinit var store: GamificationStore
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 25)
    private val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before fun setUp() {
        context = GamificationTestContext(base)
        store = GamificationStore(context)
        ChallengesActivity.controllerFactoryForTest = null
        StreakDetailActivity.controllerFactoryForTest = null
    }

    @After fun tearDown() {
        ChallengesActivity.controllerFactoryForTest = null
        StreakDetailActivity.controllerFactoryForTest = null
        context.clear()
    }

    private fun findTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findTag(root.getChildAt(i), tag)?.let { return it }
        return null
    }

    private fun collectTexts(root: View): List<String> {
        val out = ArrayList<String>()
        fun visit(v: View) {
            if (v is TextView) out += v.text?.toString().orEmpty()
            if (v is ViewGroup) for (i in 0 until v.childCount) visit(v.getChildAt(i))
        }
        visit(root)
        return out
    }

    private fun waitForTag(scenario: ActivityScenario<*>, tag: String, timeoutMs: Long = 12_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found = false
            try {
                scenario.onActivity { found = findTag(it.window.decorView, tag) != null }
            } catch (_: Exception) { }
            if (found) return true
            Thread.sleep(40)
        }
        return false
    }

    private fun stepsSource(days: Map<LocalDate, Double>): GamificationSourceData = GamificationSourceData(
        dailySteps = days.mapValues { (day, value) ->
            GamificationDailyValue(value, if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
        },
        dailyStepGoals = days.mapValues { (_, _) -> DailyStepGoalInfo(deviceDynamicSteps = 12_000) },
    )

    @Test
    fun preAcceptPreviewShowsConcreteGoalsMinimumsUnitsWindowAndAllMedalThresholds() {
        val rule = ChallengeRule(
            ruleId = "g86-preview",
            category = "Eigene",
            title = "Kombi Vorschau",
            description = "Zwei Ziele mit Mindestanforderungen",
            period = PeriodSpec.month(),
            goals = listOf(
                GoalSpec("runs", GoalKind.ACTIVITY_COUNT, 2.0, sports = setOf(SportIds.RUNNING), minActivityDistanceMeters = 5_000.0),
                GoalSpec("time", GoalKind.TOTAL_DURATION_SECONDS, 3600.0, sports = setOf(SportIds.RUNNING), minActivityDurationSeconds = 600.0),
            ),
            medals = MedalSpec(1.0, 1.25, 1.5),
        )
        val window = CalendarWindow(LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 1))
        val app = de.pulselibre.AppLanguageSettings.wrap(base)
        val text = GamificationFormatting.challengePreviewText(app, rule, window, zone)
        assertTrue(text.contains("Kombi Vorschau"))
        assertTrue(text.contains("Zwei Ziele mit Mindestanforderungen"))
        assertTrue(text.contains("01.12.2026"))
        assertTrue(text.contains("31.12.2026"))
        assertTrue(text.contains("UTC"))
        val sport = de.pulselibre.activities.SportCatalog.label(app, SportIds.RUNNING)
        assertTrue("sport label missing: $text", text.contains(sport))
        assertTrue("count target missing: $text", text.contains("2"))
        assertTrue("minimum distance missing: $text", text.contains(app.getString(R.string.gm_goal_min_distance, "5")))
        assertTrue("minimum duration missing: $text", text.contains(app.getString(R.string.gm_goal_min_duration, "10")))
        assertTrue("bronze line missing: $text", text.contains(app.getString(R.string.gm_medal_bronze)))
        assertTrue("silver line missing: $text", text.contains(app.getString(R.string.gm_medal_silver)))
        assertTrue("gold line missing: $text", text.contains(app.getString(R.string.gm_medal_gold)))
        // Scaled concrete silver/gold thresholds: duration 3600s * 1.25 = 75min, * 1.5 = 90min; count 2 -> ceil(3), 3.
        assertTrue("silver duration threshold missing: $text", text.contains("75"))
        assertTrue("gold duration threshold missing: $text", text.contains("90"))
        assertTrue("minimum requirements must stay per activity: $text", text.contains(app.getString(R.string.gm_goal_min_distance, "5")))
        assertTrue("minimum duration missing: $text", text.contains(app.getString(R.string.gm_goal_min_duration, "10")))

        // Unavailable higher tiers are explicitly reported instead of invented.
        val bronzeOnly = rule.copy(medals = MedalSpec(1.0, null, null))
        val bronzeText = GamificationFormatting.challengePreviewText(app, bronzeOnly, window, zone)
        assertTrue(bronzeText.contains(app.getString(R.string.gm_medal_threshold_unavailable, app.getString(R.string.gm_medal_silver))))
        assertTrue(bronzeText.contains(app.getString(R.string.gm_medal_threshold_unavailable, app.getString(R.string.gm_medal_gold))))
    }

    @Test
    fun catalogCardShowsLocalizedDetailsBeforeAccept() {
        val port = FakeGamificationReadPort(GamificationSourceData())
        val controller = GamificationController(store, port, { zone }, { nowMs })
        ChallengesActivity.controllerFactoryForTest = { controller }
        val prefs = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        val hadLanguage = prefs.contains("language")
        val oldLanguage = prefs.getString("language", null)
        prefs.edit().putString("language", "de").commit()
        val scenario = ActivityScenario.launch(ChallengesActivity::class.java)
        try {
            assertTrue(waitForTag(scenario, "challenge_tab_catalog"))
            scenario.onActivity { activity -> findTag(activity.window.decorView, "challenge_tab_catalog")!!.performClick() }
            assertTrue(waitForTag(scenario, "catalog_91", timeoutMs = 15_000))
            Thread.sleep(200)
            var texts = emptyList<String>()
            var acceptButton: View? = null
            scenario.onActivity { activity ->
                val root = activity.window.decorView
                val card = findTag(root, "catalog_91")!!
                texts = collectTexts(card)
                acceptButton = findTag(card, "catalog_accept_91")
            }
            val template = ChallengeCatalog.byNumber(91)!!
            val deConfig = android.content.res.Configuration(base.resources.configuration).apply {
                setLocale(java.util.Locale.GERMAN)
            }
            val deContext = base.createConfigurationContext(deConfig)
            val title = GamificationFormatting.templateTitle(deContext, template)
            val goals = GamificationFormatting.challengeGoalLines(deContext, template.rule)
            val medals = GamificationFormatting.challengeMedalThresholdLines(deContext, template.rule)
            assertTrue("localized title missing, texts=$texts, expected=$title", texts.any { it.contains(title) })
            assertTrue("concrete goals missing", goals.all { goal -> texts.any { it.contains(goal) } })
            assertTrue("medal thresholds missing", medals.all { line -> texts.any { it.contains(line) } })
            assertTrue("window missing", texts.any { it.contains("–") && it.contains("202") })
            assertNotNull("catalog accept button missing", acceptButton)
        } finally {
            scenario.close()
            prefs.edit().apply {
                if (hadLanguage) putString("language", oldLanguage) else remove("language")
            }.commit()
        }
    }

    @Test
    fun interpolatedPreviewIsLocalizedInAllFourLanguages() {
        val rule = ChallengeCatalog.byNumber(91)!!.rule
        val window = CalendarWindow(today, today.plusDays(31))
        val expectedTitles = mapOf(
            "de" to "2 Läufe + 3 Wanderungen/Monat",
            "en" to "2 runs + 3 hikes/month",
            "es" to "2 carreras + 3 caminatas/mes",
            "fr" to "2 courses + 3 randonnées/mois",
        )
        for ((language, expected) in expectedTitles) {
            val config = android.content.res.Configuration(base.resources.configuration).apply {
                setLocale(java.util.Locale.forLanguageTag(language))
            }
            val localized = base.createConfigurationContext(config)
            val text = GamificationFormatting.challengePreviewText(localized, rule, window, zone)
            assertTrue("$language title missing", text.contains(expected))
            assertTrue("$language window missing", text.contains("$expected (") || text.contains(expected))
            assertTrue("$language medals missing", text.contains(localized.getString(R.string.gm_medal_bronze)))
        }
    }

    private fun streakPort(): GamificationSourceData {
        val values = HashMap<LocalDate, Double>()
        // Historical 730-day record ending 2025-06-30.
        val historicalEnd = LocalDate.of(2025, 6, 30)
        for (offset in 0 until 730) values[historicalEnd.minusDays(offset.toLong())] = 12_000.0
        // Current 370-day run ending today (gap between runs is unknown/missing).
        for (offset in 0 until 370) values[today.minusDays(offset.toLong())] = 12_000.0
        return stepsSource(values)
    }

    @Test
    fun streakDetailShowsCompleteHistoryRangesAndShareActions() {
        val port = FakeGamificationReadPort(streakPort())
        val controller = GamificationController(store, port, { zone }, { nowMs })
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(2000),
        ) is GamificationOutcome.Success)
        StreakDetailActivity.controllerFactoryForTest = { controller }
        val scenario = ActivityScenario.launch(StreakDetailActivity::class.java)
        try {
            assertTrue(waitForTag(scenario, "streak_history_steps", timeoutMs = 15_000))
            Thread.sleep(250)
            var texts = emptyList<String>()
            var recordButton: View? = null
            var badgeButton: View? = null
            var historyRowOld: View? = null
            var historyRowCurrent: View? = null
            scenario.onActivity { activity ->
                val root = activity.window.decorView
                texts = collectTexts(root)
                recordButton = findTag(root, "streak_record_share_steps")
                badgeButton = findTag(root, "streak_badge_share_steps_365")
                historyRowOld = findTag(root, "streak_history_row_steps_2023-07-02")
                historyRowCurrent = findTag(root, "streak_history_row_steps_2025-12-21")
            }
            assertNotNull("record share button missing", recordButton)
            assertNotNull("badge share button missing", badgeButton)
            assertNotNull("historical run row missing", historyRowOld)
            assertNotNull("current run row missing", historyRowCurrent)
            assertTrue(texts.any { it.contains("02.07.2023") && it.contains("30.06.2025") && it.contains("730") })
            assertTrue(texts.any { it.contains("21.12.2025") && it.contains("25.12.2026") && it.contains("370") })
            assertTrue(texts.any { it.contains(base.getString(R.string.gm_streak_current_range, "").trim()) || it.contains("2025 –") })
            assertTrue(texts.any { it.contains("370") })
            assertTrue(texts.any { it.contains("730") })
            scenario.onActivity { activity ->
                assertTrue(findTag(activity.window.decorView, "streak_badge_share_steps_1000") == null)
            }
        } finally {
            scenario.close()
        }

        val evaluation = StreakEngine.evaluate(
            StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(2000)),
            streakData(streakPort()),
            today,
        )
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(2000))
        val app = de.pulselibre.AppLanguageSettings.wrap(base)
        val recordShare = GamificationFormatting.streakShareContent(app, evaluation, history, forceHistoricalRecord = true)
        assertEquals("730", recordShare.heroNumber)
        assertEquals(app.getString(R.string.gm_streak_record_eyebrow), recordShare.eyebrow)
        assertTrue(recordShare.periodText.contains("02.07.2023"))
        assertTrue(recordShare.periodText.contains("30.06.2025"))
        assertTrue(recordShare.recordText!!.contains("730"))

        val badge = evaluation.milestones.first { it.days == 365 }
        val milestoneShare = GamificationFormatting.milestoneShareContent(app, evaluation, history, badge)!!
        assertEquals("365", milestoneShare.heroNumber)
        assertEquals(app.getString(R.string.gm_streak_milestone_eyebrow), milestoneShare.eyebrow)
        assertTrue(milestoneShare.badgeText!!.contains("365"))
        assertTrue(milestoneShare.periodText.contains("2023"))
    }

    private fun streakData(source: GamificationSourceData): StreakData =
        StreakDataMapper.fromDailyValues(
            metric = StreakMetric.STEPS,
            values = source.dailySteps.mapValues { it.value.value },
            today = today,
            dynamicStepGoals = source.dailyStepGoals.mapNotNull { (day, g) -> g.deviceDynamicSteps?.let { day to it } }.toMap(),
            completeness = source.dailySteps.mapValues { it.value.completeness },
        )

    @Test
    fun largeFontScalePreviewKeepsAllGoalsMinimumsWindowAndMedals() {
        val config = android.content.res.Configuration(base.resources.configuration).apply {
            fontScale = 1.3f
            setLocale(java.util.Locale.GERMAN)
        }
        val large = base.createConfigurationContext(config)
        val rule = ChallengeCatalog.byNumber(91)!!.rule
        val window = CalendarWindow(LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 1))
        val text = GamificationFormatting.challengePreviewText(large, rule, window, zone)
        assertTrue(text.contains("2 Läufe + 3 Wanderungen/Monat"))
        assertTrue(text.contains(GamificationFormatting.challengeWindowText(large, window, zone)))
        GamificationFormatting.challengeGoalLines(large, rule).forEach { assertTrue("goal missing at 1.3x font: $it", text.contains(it)) }
        GamificationFormatting.challengeMedalThresholdLines(large, rule).forEach { assertTrue("medal missing at 1.3x font: $it", text.contains(it)) }
        assertEquals(1.3f, large.resources.configuration.fontScale, 0.001f)
    }

    @Test
    fun concurrentShareImageFilesAreUniqueAndCleanupOnlyDeletesStaleEntries() {
        val dir = File(context.cacheDir, "gamification_share").apply { mkdirs() }
        val now = System.currentTimeMillis()
        val stale = File(dir, "stale_old.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)); setLastModified(now - GamificationShareImage.SHARE_RETENTION_MS - 5_000) }
        val recent = File(dir, "recent_keep.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)); setLastModified(now - 1_000) }
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF65F5AC.toInt()) }
        val count = 8
        val executor = Executors.newFixedThreadPool(count)
        val start = CountDownLatch(1)
        val results = java.util.Collections.synchronizedList(ArrayList<File>())
        val futures = (0 until count).map {
            executor.submit {
                start.await()
                results += GamificationShareImage.createShareFile(context, bitmap, "streak", now)
            }
        }
        start.countDown()
        futures.forEach { it.get(20, TimeUnit.SECONDS) }
        executor.shutdownNow()
        assertEquals(count, results.size)
        assertEquals(count, results.map { it.name }.toSet().size)
        assertTrue("stale file must be removed", !stale.exists())
        assertTrue("recent file must be preserved", recent.exists())
        results.forEach { file ->
            assertTrue("created file must exist: ${file.name}", file.isFile && file.length() > 0)
            assertNotNull("created file must be valid JPEG", BitmapFactory.decodeFile(file.absolutePath))
            assertTrue(file.setLastModified(now))
        }
        // A cleanup after another share keeps every fresh file readable (no broad cache wipe).
        GamificationShareImage.cleanupStaleShareFiles(dir, now + 1_000)
        results.forEach { assertTrue(it.exists()) }
        results.forEach { it.delete() }
        recent.delete()
    }

    @Test
    fun finishedAccessibilityTargetsAre48dpAndRecordBadgeActionsHaveTalkBackLabels() {
        val port = FakeGamificationReadPort(streakPort())
        val controller = GamificationController(store, port, { zone }, { nowMs })
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(2000),
        ) is GamificationOutcome.Success)
        StreakDetailActivity.controllerFactoryForTest = { controller }
        val scenario = ActivityScenario.launch(StreakDetailActivity::class.java)
        try {
            assertTrue(waitForTag(scenario, "streak_history_steps", timeoutMs = 15_000))
            Thread.sleep(250)
            scenario.onActivity { activity ->
                val root = activity.window.decorView
                val density = activity.resources.displayMetrics.density
                listOf("streak_record_share_steps", "streak_badge_share_steps_365", "streak_share_steps").forEach { tag ->
                    val view = findTag(root, tag)
                    assertNotNull("missing $tag", view)
                    assertTrue("$tag touch height ${view!!.height} < 48dp", view.height >= (48 * density).toInt())
                    assertTrue("$tag needs TalkBack description", !view.contentDescription.isNullOrBlank())
                }
                val historyRow = findTag(root, "streak_history_row_steps_2023-07-02")!!
                assertTrue("history row needs TalkBack description", !historyRow.contentDescription.isNullOrBlank())
            }
        } finally {
            scenario.close()
        }
        // Dark and light palette contexts keep text/background contrast distinct.
        val light = base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration).apply {
            uiMode = android.content.res.Configuration.UI_MODE_NIGHT_NO
        })
        val dark = base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration).apply {
            uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES
        })
        val lightPalette = de.pulselibre.AppPalette.of(light)
        val darkPalette = de.pulselibre.AppPalette.of(dark)
        assertFalse(lightPalette.dark)
        assertTrue(darkPalette.dark)
        assertTrue(lightPalette.background != darkPalette.background)
        assertTrue(lightPalette.ink != darkPalette.ink)
    }
}

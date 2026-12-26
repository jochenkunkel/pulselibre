package de.pulselibre.gamification

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.AppSettingsBackup
import de.pulselibre.DialogTestSupport
import de.pulselibre.MainActivity
import de.pulselibre.R
import de.pulselibre.StepGoalSettings
import de.pulselibre.WearableStatusControl
import androidx.appcompat.app.AlertDialog
import android.widget.EditText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.text.NumberFormat
import java.util.Locale

/** G8.7 final QA: v2 migration + combined backup, 120x4 localized previews and screen accessibility audit. */
@RunWith(AndroidJUnit4::class)
class GamificationG87InstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private lateinit var store: GamificationStore
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 26)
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

    private fun waitForTag(scenario: ActivityScenario<*>, tag: String, timeoutMs: Long = 15_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found = false
            try {
                scenario.onActivity { activity -> found = findTag(activity.window.decorView, tag) != null }
            } catch (_: Exception) { }
            if (found) return true
            Thread.sleep(40)
        }
        return false
    }

    @Test
    fun stateV2ChunksAndCombinedBackupRestoreKeepStateAndProfileGoalHistory() {
        val rule = ChallengeCatalog.byNumber(91)!!.rule
        val accepted = ChallengeSnapshots.accept(rule, today, zone, nowMs, "g87-v2-instance")
        assertTrue(accepted is AcceptanceResult.Accepted)
        val snapshot = (accepted as AcceptanceResult.Accepted).snapshot
        val history = StreakGoalHistory(listOf(
            GoalHistoryEntry(today.minusDays(100), StreakGoalSettings.stepsFixed(12_000)),
            GoalHistoryEntry(today.minusDays(2), StreakGoalSettings.stepsFixed(15_000)),
        ))
        val state = GamificationState(
            preferences = StreakPreferences(
                histories = mapOf(StreakMetric.STEPS to history),
                pauseDates = setOf(today.minusDays(1)),
            ),
            customRules = listOf(rule.copy(ruleId = "custom-g87", templateId = null, catalogNumber = null)),
            instances = listOf(ChallengeInstance(snapshot)),
            suggestionNonce = 5L,
        )
        val legacyJson = GamificationStateCodec.encode(state)
            .replaceFirst("\"schemaVersion\":3", "\"schemaVersion\":2")
            .replace(",\"retroactiveFixedGoals\":{}", "")
        assertFalse("v2 test fixture must omit retroactiveFixedGoals", legacyJson.contains("retroactiveFixedGoals"))
        val chunks = GamificationStateChunks.split(legacyJson, chunkSize = 220)
        assertTrue(chunks.size > 1)
        val prefs = context.getSharedPreferences(GamificationStore.STORE, Context.MODE_PRIVATE)
        val legacyEdit = prefs.edit().clear()
        chunks.forEachIndexed { index, chunk -> legacyEdit.putString("state_v2_" + index.toString().padStart(3, '0'), chunk) }
        assertTrue(legacyEdit.commit())

        val loaded = store.load()
        assertTrue(loaded is GamificationStore.Load.Loaded)
        assertEquals(state, (loaded as GamificationStore.Load.Loaded).state)
        assertTrue(prefs.all.keys.any { it.startsWith("state_v3_") })
        assertFalse(prefs.all.keys.any { it.startsWith("state_v2_") })

        StepGoalSettings.recordProfileGoal(context, "12000", today.minusDays(5), today)
        StepGoalSettings.recordProfileGoal(context, "15000", today, today)
        assertTrue(StepGoalSettings.saveDynamicCap(context, 12_000))
        val lines = ArrayList<String>()
        AppSettingsBackup.export(context, lines::add)
        assertTrue(lines.any { it.contains("\"store\":\"gamification\"") })
        assertTrue(lines.any { it.contains("\"store\":\"step_goals\"") })

        store.clear()
        StepGoalSettings.clear(context)
        AppSettingsBackup.restore(context, AppSettingsBackup.validateAll(lines.asSequence()))
        assertEquals(state, (store.load() as GamificationStore.Load.Loaded).state)
        assertEquals(12_000, StepGoalSettings.ownGoal(context, today.minusDays(5), today))
        assertEquals(15_000, StepGoalSettings.ownGoal(context, today, today))
        assertEquals(12_000, StepGoalSettings.dynamicCap(context))
    }

    @Test
    fun all120TemplatePreviewsAreCompleteInAllFourLanguages() {
        val languages = mapOf(
            "de" to Locale.GERMAN,
            "en" to Locale.ENGLISH,
            "es" to Locale.forLanguageTag("es"),
            "fr" to Locale.FRENCH,
        )
        val anchor = LocalDate.of(2026, 12, 26)
        for ((tag, locale) in languages) {
            val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
            val localized = base.createConfigurationContext(config)
            val catalogLanguage = CatalogLanguage.from(tag)
            for (template in ChallengeCatalog.TEMPLATES) {
                val window = CalendarWindows.resolve(template.rule.period, anchor)
                val preview = GamificationFormatting.challengePreviewText(localized, template.rule, window, zone)
                val title = ChallengeCatalogLocalization.title(template.catalogNumber, catalogLanguage)!!
                val description = ChallengeCatalogLocalization.description(template.catalogNumber, catalogLanguage)!!
                assertTrue("$tag #${template.catalogNumber} title missing", preview.contains(title))
                assertTrue("$tag #${template.catalogNumber} description missing", preview.contains(description))
                assertTrue("$tag #${template.catalogNumber} window missing", preview.contains(GamificationFormatting.challengeWindowText(localized, window, zone)))
                for (line in GamificationFormatting.challengeGoalLines(localized, template.rule)) {
                    assertTrue("$tag #${template.catalogNumber} goal missing: $line", preview.contains(line))
                }
                for (line in GamificationFormatting.challengeMedalThresholdLines(localized, template.rule)) {
                    assertTrue("$tag #${template.catalogNumber} medal missing: $line", preview.contains(line))
                }
            }
        }
    }

    private fun spoken(view: View): String {
        view.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
        (view as? TextView)?.text?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
        if (view is ViewGroup) {
            val out = StringBuilder()
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                if (child.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) continue
                val label = spoken(child)
                if (label.isNotBlank()) {
                    if (out.isNotEmpty()) out.append(' ')
                    out.append(label)
                }
            }
            return out.toString()
        }
        return ""
    }

    private fun problemsIn(root: View, where: String, density: Float): List<String> {
        val problems = ArrayList<String>()
        val minPx = (48 * density).toInt() - 1
        fun walk(view: View) {
            if (view.isClickable && view.isEnabled && view.isShown && view.width > 0 && view.height > 0) {
                if (spoken(view).isBlank()) problems += "$where: unlabeled clickable ${view.javaClass.simpleName} tag=${view.tag}"
                if (view.width < minPx || view.height < minPx) {
                    problems += "$where: touch target ${view.width}x${view.height}px < 48dp ${view.javaClass.simpleName} tag=${view.tag}"
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(root)
        return problems
    }

    @Test
    fun challengesAndStreakScreensMeetTouchAndTalkBackAudit() {
        val problems = ArrayList<String>()
        val controller = GamificationController(store, FakeGamificationReadPort(GamificationSourceData()), { zone }, { nowMs })
        ChallengesActivity.controllerFactoryForTest = { controller }
        ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
            assertTrue(waitForTag(scenario, "challenge_tab_overview"))
            Thread.sleep(250)
            scenario.onActivity { activity ->
                val root = activity.window.decorView
                problems += problemsIn(root, "challenges-overview", activity.resources.displayMetrics.density)
            }
            scenario.onActivity { activity -> findTag(activity.window.decorView, "challenge_tab_custom")!!.performClick() }
            assertTrue(waitForTag(scenario, "custom_builder"))
            Thread.sleep(200)
            scenario.onActivity { activity ->
                problems += problemsIn(activity.window.decorView, "challenges-custom", activity.resources.displayMetrics.density)
            }
            scenario.onActivity { activity -> findTag(activity.window.decorView, "challenge_tab_catalog")!!.performClick() }
            assertTrue(waitForTag(scenario, "catalog_91"))
            Thread.sleep(200)
            scenario.onActivity { activity ->
                val card = findTag(activity.window.decorView, "catalog_91")
                assertNotNull("catalog card missing", card)
                problems += problemsIn(card!!, "challenges-catalog-card", activity.resources.displayMetrics.density)
            }
        }
        ChallengesActivity.controllerFactoryForTest = null
        val streakPort = FakeGamificationReadPort(GamificationSourceData(
            dailySteps = (0 until 3).associate { offset ->
                val day = today.minusDays(offset.toLong())
                day to GamificationDailyValue(12_000.0, if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE)
            }
        ))
        StreakDetailActivity.controllerFactoryForTest = {
            GamificationController(store, streakPort, { zone }, { nowMs })
        }
        ActivityScenario.launch(StreakDetailActivity::class.java).use { scenario ->
            assertTrue(waitForTag(scenario, "streak_history_steps"))
            Thread.sleep(250)
            scenario.onActivity { activity ->
                problems += problemsIn(activity.window.decorView, "streak-detail", activity.resources.displayMetrics.density)
            }
        }
        assertTrue("accessibility problems:\n" + problems.distinct().joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun numbersDatesAndGeneratedTitlesUseSelectedAppLanguageNotSystemLocale() {
        val sampleDay = LocalDate.of(2026, 12, 31)
        val generated = ChallengeGenerator().generate(GeneratorRequest(seed = 42L, count = 1)).single()
        val oldDefault = Locale.getDefault()
        try {
            val languages = mapOf(
                "de" to Locale.GERMAN,
                "en" to Locale.ENGLISH,
                "es" to Locale.forLanguageTag("es"),
                "fr" to Locale.FRENCH,
            )
            for ((tag, locale) in languages) {
                // Deliberately set a system locale different from the app language for every iteration.
                Locale.setDefault(if (tag == "en") Locale.GERMANY else Locale.US)
                val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
                val ctx = base.createConfigurationContext(config)
                assertEquals("$tag number", NumberFormat.getNumberInstance(locale).format(12_000.0), GamificationFormatting.number(ctx, 12_000.0))
                assertEquals("$tag integer", NumberFormat.getIntegerInstance(locale).format(12_000L), GamificationFormatting.integer(ctx, 12_000L))
                val datePattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "yMMdd")
                assertEquals("$tag date", sampleDay.format(DateTimeFormatter.ofPattern(datePattern, locale)), GamificationFormatting.formatDate(ctx, sampleDay))

                val expectedTitle = GeneratedChallengeLocalization.title(generated, CatalogLanguage.from(tag))!!
                assertEquals("$tag generated title", expectedTitle, GamificationFormatting.challengeTitle(ctx, generated))
                assertTrue("$tag generated description", GamificationFormatting.challengeDescription(ctx, generated).contains(expectedTitle))
                if (tag != "de") assertTrue("$tag must differ from canonical German title", expectedTitle != generated.title)
                assertTrue("$tag category", GamificationFormatting.challengeCategory(ctx, "Vorschlag").isNotBlank())
                val custom = generated.copy(ruleId = "custom-free-text", templateId = null, catalogNumber = null, title = "Mein eigener Titel")
                assertEquals("$tag custom title must stay unchanged", "Mein eigener Titel", GamificationFormatting.challengeTitle(ctx, custom))

                val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(2_000))
                val observations = (0 until 1_000).map { offset ->
                    StreakObservation(today.minusDays(offset.toLong()), 12_000.0, DayCompleteness.COMPLETE, "d", "r$offset")
                }
                val evaluation = StreakEngine.evaluate(history, StreakData(observations), today)
                val record = GamificationFormatting.streakShareContent(ctx, evaluation, history, forceHistoricalRecord = true)
                assertEquals("$tag four-digit streak", GamificationFormatting.integer(ctx, 1_000L), record.heroNumber)
                assertEquals("$tag record unit must stay short", ctx.getString(R.string.gm_streak_days), record.heroUnit)
                assertTrue("$tag hero unit must fit ring width", record.heroUnit.length <= 12)
                val bitmap = android.graphics.Bitmap.createBitmap(1080, 1350, android.graphics.Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bitmap)
                val rendered = GamificationShareImage.renderStreak(ctx, record)
                assertTrue(rendered.width == 1080 && rendered.height == 1350)
                // Renderer must not throw for long localized titles either.
                val longTemplate = ChallengeCatalog.byNumber(100)!!.rule
                val snapshot = (ChallengeSnapshots.accept(longTemplate, today, zone, nowMs, "locale-100-$tag") as AcceptanceResult.Accepted).snapshot
                val content = GamificationFormatting.challengeShareContent(ctx, ChallengeEngine.evaluate(snapshot, ChallengeData.EMPTY, nowMs))
                assertTrue(GamificationShareImage.renderChallenge(ctx, content).width == 1080)
                canvas.drawColor(0)
            }
        } finally {
            Locale.setDefault(oldDefault)
        }
    }

    @Test
    fun savingPersonalSettingsRefreshesHomeStreakCardThroughStatusHeaderPath() {
        val today = LocalDate.of(2026, 12, 26)
        val zone = ZoneId.of("UTC")
        val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val isolated = GamificationTestContext(base)
        try {
            val store = GamificationStore(isolated)
            val port = FakeGamificationReadPort(GamificationSourceData(
                dailySteps = mapOf(
                    today to GamificationDailyValue(10_000.0, DayCompleteness.PARTIAL),
                    today.minusDays(1) to GamificationDailyValue(10_000.0, DayCompleteness.COMPLETE),
                ),
            ))
            val controller = GamificationController(store, port, { zone }, { nowMs })
            assertTrue(controller.configureStreakGoal(
                StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(30),
            ) is GamificationOutcome.Success)
            MainActivity.streakControllerFactoryForTest = { controller }
            GamificationSettingsDialog.controllerFactoryForTest = { controller }
            val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            var goalBefore = ""
            var goalAfter = ""
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                // Wait until the status-header path's real home streak card rendered its goal.
                val deadline = System.currentTimeMillis() + 20_000
                while (System.currentTimeMillis() < deadline && !goalBefore.contains("12")) {
                    scenario.onActivity { activity ->
                        goalBefore = findTag(activity.window.decorView, "streak_summary_goal")?.let { (it as? android.widget.TextView)?.text?.toString() } ?: ""
                    }
                    if (!goalBefore.contains("12")) Thread.sleep(80)
                }
                assertTrue("home streak card goal not rendered: '$goalBefore'", goalBefore.contains("12"))
                var personalTitle = ""
                var gmTitle = ""
                scenario.onActivity { activity ->
                    personalTitle = activity.getString(R.string.settings_title)
                    gmTitle = activity.getString(R.string.gm_settings_title)
                    val settings = findTag(activity.window.decorView, WearableStatusControl.TAG_SETTINGS)
                    assertNotNull("status header settings zone missing", settings)
                    settings!!.performClick()
                }
                val personal = DialogTestSupport.awaitDialog(personalTitle)
                // Open gamification settings from the personal settings dialog.
                instrumentation.runOnMainSync {
                    val gmButton = personal.window!!.decorView.findViewWithTag<View>("settings_gamification")
                    assertNotNull("gamification settings entry missing", gmButton)
                    gmButton!!.performClick()
                }
                val gm = DialogTestSupport.awaitDialog(gmTitle)
                instrumentation.runOnMainSync {
                    val streaks = gm.window!!.decorView.findViewWithTag<View>("settings_gm_streaks")
                    assertNotNull("streak switch missing", streaks)
                    streaks!!.performClick()
                    gm.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                }
                // The G8.7 header settings path must refresh the visible streak card without reopening the screen.
                val updateDeadline = System.currentTimeMillis() + 20_000
                var cardHidden = false
                while (System.currentTimeMillis() < updateDeadline && !cardHidden) {
                    scenario.onActivity { activity ->
                        val card = findTag(activity.window.decorView, "streak_summary_view")
                        cardHidden = card != null && card.visibility == View.GONE
                    }
                    if (!cardHidden) Thread.sleep(80)
                }
                assertTrue("streak card did not refresh after personal settings save (cardHidden=$cardHidden)", cardHidden)
                val saved = (controller.loadState() as GamificationOutcome.Success).value
                assertFalse("streak toggle must be persisted", saved.preferences.streaksEnabled)
                assertTrue("streak setting change must be persisted", saved.preferences.gamificationEnabled)
            }
        } finally {
            MainActivity.streakControllerFactoryForTest = null
            GamificationSettingsDialog.controllerFactoryForTest = null
            isolated.clear()
        }
    }
}

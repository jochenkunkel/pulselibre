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
import de.pulselibre.StepGoalSettings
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
}

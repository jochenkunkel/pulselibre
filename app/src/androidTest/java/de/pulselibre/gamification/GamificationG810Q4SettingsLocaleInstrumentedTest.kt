package de.pulselibre.gamification

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.AppLanguage
import de.pulselibre.AppLanguageSettings
import de.pulselibre.StepGoalSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** Real settings-dialog localized no-op save/reopen regression for DE/EN/ES/FR. */
@RunWith(AndroidJUnit4::class)
class GamificationG810Q4SettingsLocaleInstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.now(zone)

    @Test
    fun localizedPrefilledValuesSurviveSaveReopenAndSecondNoOpSave() {
        val appearance = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        val stepGoals = base.getSharedPreferences(StepGoalSettings.STORE, Context.MODE_PRIVATE)
        val oldAppearance = appearance.all.toMap()
        val oldStepGoals = stepGoals.all.toMap()
        val oldDefaultLocale = Locale.getDefault()
        try {
            val configurations = listOf(
                "de" to Locale.GERMAN,
                "en" to Locale.ENGLISH,
                "es" to Locale.forLanguageTag("es"),
                "fr" to Locale.FRENCH,
            )
            for ((tag, appLocale) in configurations) {
                // Deliberately keep the process/system default different from the selected app language.
                Locale.setDefault(if (tag == "en") Locale.GERMANY else Locale.US)
                assertTrue(appearance.edit().putString("language", tag).commit())
                assertTrue(StepGoalSettings.saveDynamicCap(base, 12_000))

                val context = GamificationTestContext(base)
                try {
                    val store = GamificationStore(context)
                    val default = GamificationState.newInstall(today, 12_000)
                    var preferences = default.preferences
                        .withGoalChange(StreakMetric.STEPS, today, StreakGoalSettings.stepsFixed(12_000))
                        .enableMetric(
                            StreakMetric.ACTIVE_CALORIES_KCAL,
                            today,
                            StreakGoalSettings.activeCalories(1_250.5),
                        )
                        .enableMetric(
                            StreakMetric.ACTIVE_MINUTES,
                            today,
                            StreakGoalSettings.activeMinutes(1_250.5),
                        )
                    preferences = preferences.copy(
                        enabledMetrics = preferences.enabledMetrics + StreakMetric.STEPS +
                            StreakMetric.ACTIVE_CALORIES_KCAL + StreakMetric.ACTIVE_MINUTES,
                    )
                    assertTrue(store.save(default.copy(preferences = preferences)))
                    val controller = GamificationController(
                        store = store,
                        readPort = FakeGamificationReadPort(),
                        zoneProvider = { zone },
                        nowProvider = { today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli() },
                        dynamicCapProvider = { StepGoalSettings.dynamicCap(base) },
                    )
                    GamificationSettingsDialog.controllerFactoryForTest = { controller }

                    val scenario = ActivityScenario.launch(ChallengesActivity::class.java)
                    try {
                        repeat(2) { openIndex ->
                            var shown: androidx.appcompat.app.AlertDialog? = null
                            scenario.onActivity { activity ->
                                val appContext = AppLanguageSettings.wrap(activity)
                                assertEquals(appLocale.language, appContext.resources.configuration.locales[0].language)
                                shown = GamificationSettingsDialog.show(activity)
                            }
                            val dialog = requireNotNull(shown)
                            val decor = requireNotNull(dialog.window).decorView
                            val fixedSteps = decor.findViewWithTag<android.widget.EditText>("settings_gm_fixed_steps")
                            val dynamicCap = decor.findViewWithTag<android.widget.EditText>("settings_gm_dynamic_cap")
                            val calories = decor.findViewWithTag<android.widget.EditText>("settings_gm_calories_goal")
                            val minutes = decor.findViewWithTag<android.widget.EditText>("settings_gm_minutes_goal")
                            assertEquals(
                                "$tag fixed step goal, open $openIndex",
                                GamificationFormatting.integer(dialog.context, 12_000L),
                                fixedSteps.text.toString(),
                            )
                            assertEquals(
                                "$tag dynamic cap, open $openIndex",
                                GamificationFormatting.integer(dialog.context, 12_000L),
                                dynamicCap.text.toString(),
                            )
                            assertEquals(
                                "$tag active calories, open $openIndex",
                                GamificationFormatting.number(dialog.context, 1_250.5),
                                calories.text.toString(),
                            )
                            assertTrue(
                                "$tag calories field must permit localized decimal input",
                                calories.inputType and android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL != 0,
                            )
                            assertEquals(
                                "$tag active minutes, open $openIndex",
                                GamificationFormatting.number(dialog.context, 1_250.5),
                                minutes.text.toString(),
                            )
                            assertTrue(
                                "$tag minutes field must permit localized decimal input",
                                minutes.inputType and android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL != 0,
                            )
                            if (tag == "fr") {
                                assertTrue(
                                    "French fixture should exercise a protected grouping space",
                                    calories.text.any { it == '\u00a0' || it == '\u202f' },
                                )
                            }
                            scenario.onActivity {
                                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                            }

                            val persisted = (controller.loadState() as GamificationOutcome.Success).value
                            assertEquals(
                                "$tag fixed step value after no-op save",
                                12_000,
                                (persisted.preferences.historyFor(StreakMetric.STEPS)
                                    .resolveForEvaluation(today)!!.stepRule as StepGoalRule.Fixed).steps,
                            )
                            assertEquals(12_000, StepGoalSettings.dynamicCap(base))
                            assertEquals(
                                1_250.5,
                                persisted.preferences.historyFor(StreakMetric.ACTIVE_CALORIES_KCAL)
                                    .resolveForEvaluation(today)!!.fixedTarget!!,
                                0.0,
                            )
                            assertEquals(
                                1_250.5,
                                persisted.preferences.historyFor(StreakMetric.ACTIVE_MINUTES)
                                    .resolveForEvaluation(today)!!.fixedTarget!!,
                                0.0,
                            )
                        }
                    } finally {
                        scenario.close()
                    }
                } finally {
                    GamificationSettingsDialog.controllerFactoryForTest = null
                    context.clear()
                }
            }
        } finally {
            GamificationSettingsDialog.controllerFactoryForTest = null
            Locale.setDefault(oldDefaultLocale)
            restorePreferences(appearance, oldAppearance)
            restorePreferences(stepGoals, oldStepGoals)
        }
    }

    private fun restorePreferences(preferences: SharedPreferences, values: Map<String, Any?>) {
        val edit = preferences.edit().clear()
        values.forEach { (key, value) ->
            when (value) {
                is String -> edit.putString(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                null -> Unit
            }
        }
        assertTrue("fixture preferences must be restored", edit.commit())
    }

    private fun unchangedSavePreservesHistory(
        metric: StreakMetric,
        todayGoal: StreakGoalSettings,
        futureGoal: StreakGoalSettings,
    ) {
        val stepGoals = base.getSharedPreferences(StepGoalSettings.STORE, Context.MODE_PRIVATE)
        val oldStepGoals = stepGoals.all.toMap()
        val isolated = GamificationTestContext(base)
        try {
            assertTrue(StepGoalSettings.saveDynamicCap(base, 12_000))
            val store = GamificationStore(isolated)
            var preferences = GamificationState.newInstall(today, 12_000).preferences
            preferences = preferences
                .withGoalChange(metric, today.minusDays(5), todayGoal)
                .withGoalChange(metric, today, todayGoal)
                .withGoalChange(metric, today.plusDays(1), futureGoal)
            assertTrue(store.save(GamificationState(preferences = preferences)))
            val beforeEntries = preferences.historyFor(metric).entries
            val controller = GamificationController(
                store = store,
                readPort = FakeGamificationReadPort(),
                zoneProvider = { zone },
                nowProvider = { today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli() },
                dynamicCapProvider = { StepGoalSettings.dynamicCap(base) },
            )
            GamificationSettingsDialog.controllerFactoryForTest = { controller }
            val scenario = ActivityScenario.launch(ChallengesActivity::class.java)
            try {
                var shown: androidx.appcompat.app.AlertDialog? = null
                scenario.onActivity { activity -> shown = GamificationSettingsDialog.show(activity) }
                val dialog = requireNotNull(shown)
                scenario.onActivity {
                    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                }
                val saved = (controller.loadState() as GamificationOutcome.Success).value.preferences
                val history = saved.historyFor(metric)
                assertEquals("$metric unchanged save must preserve the exact history entries", beforeEntries, history.entries)
                assertEquals("$metric today goal", todayGoal, history.resolveForEvaluation(today))
                assertEquals("$metric tomorrow goal", futureGoal, history.resolveForEvaluation(today.plusDays(1)))
                assertEquals("$metric historical goal", todayGoal, history.resolveForEvaluation(today.minusDays(5)))
            } finally {
                scenario.close()
            }
        } finally {
            GamificationSettingsDialog.controllerFactoryForTest = null
            isolated.clear()
            restorePreferences(stepGoals, oldStepGoals)
        }
    }

    @Test
    fun pendingTomorrowStepGoalSurvivesUnchangedSave() {
        unchangedSavePreservesHistory(
            StreakMetric.STEPS,
            StreakGoalSettings.stepsFixed(12_000),
            StreakGoalSettings.stepsFixed(10_000),
        )
    }

    @Test
    fun pendingTomorrowCalorieGoalSurvivesUnchangedSave() {
        unchangedSavePreservesHistory(
            StreakMetric.ACTIVE_CALORIES_KCAL,
            StreakGoalSettings.activeCalories(500.0),
            StreakGoalSettings.activeCalories(400.0),
        )
    }

    @Test
    fun pendingTomorrowMinuteGoalSurvivesUnchangedSave() {
        unchangedSavePreservesHistory(
            StreakMetric.ACTIVE_MINUTES,
            StreakGoalSettings.activeMinutes(30.0),
            StreakGoalSettings.activeMinutes(45.0),
        )
    }

    @Test
    fun fractionalCaloriesAndMinutesDoNotRoundOnUnchangedSave() {
        unchangedSavePreservesHistory(
            StreakMetric.ACTIVE_CALORIES_KCAL,
            StreakGoalSettings.activeCalories(640.25),
            StreakGoalSettings.activeCalories(610.75),
        )
        unchangedSavePreservesHistory(
            StreakMetric.ACTIVE_MINUTES,
            StreakGoalSettings.activeMinutes(30.25),
            StreakGoalSettings.activeMinutes(20.75),
        )
    }
}

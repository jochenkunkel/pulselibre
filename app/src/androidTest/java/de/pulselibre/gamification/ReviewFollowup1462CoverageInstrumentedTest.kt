package de.pulselibre.gamification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppLanguageSettings
import de.pulselibre.R
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent control probes for #1462 share plurals across all four plans/locales and rendered posters. */
@RunWith(AndroidJUnit4::class)
class ReviewFollowup1462CoverageInstrumentedTest {
    private val base: Context get() = ApplicationProvider.getApplicationContext()
    private val zone: ZoneId = ZoneId.of("UTC")
    private val today: LocalDate = LocalDate.of(2026, 12, 25)

    private data class Phrases(val singular: String, val plural: String)

    private val expected = mapOf(
        "de" to mapOf(
            "unbroken" to Phrases("Tag in Folge – jeden Tag mindestens", "Tage in Folge – jeden Tag mindestens"),
            "retroactive" to Phrases("erfolgreicher Tag rückwirkend mit festem Ziel", "erfolgreiche Tage rückwirkend mit festem Ziel"),
            "paused" to Phrases("erfolgreicher Tag mit freiwilliger Erholungspause", "erfolgreiche Tage mit freiwilliger Erholungspause"),
            "variable" to Phrases("erfolgreicher Tag im jeweiligen Tagesziel", "erfolgreiche Tage im jeweiligen Tagesziel"),
        ),
        "en" to mapOf(
            "unbroken" to Phrases("day in a row – at least", "days in a row – at least"),
            "retroactive" to Phrases("successful day retroactively with fixed goal", "successful days retroactively with fixed goal"),
            "paused" to Phrases("successful day with a voluntary recovery pause", "successful days with a voluntary recovery pause"),
            "variable" to Phrases("successful day under the respective daily goal", "successful days under the respective daily goal"),
        ),
        "es" to mapOf(
            "unbroken" to Phrases("día seguido – al menos", "días seguidos – al menos"),
            "retroactive" to Phrases("día exitoso retroactivo con objetivo fijo", "días exitosos retroactivos con objetivo fijo"),
            "paused" to Phrases("día exitoso con pausa de recuperación voluntaria", "días exitosos con pausa de recuperación voluntaria"),
            "variable" to Phrases("día exitoso con el objetivo diario correspondiente", "días exitosos con el objetivo diario correspondiente"),
        ),
        "fr" to mapOf(
            "unbroken" to Phrases("jour d’affilée – au moins", "jours d’affilée – au moins"),
            "retroactive" to Phrases("jour réussi rétroactivement avec objectif fixe", "jours réussis rétroactivement avec objectif fixe"),
            "paused" to Phrases("jour réussi avec une pause de récupération volontaire", "jours réussis avec une pause de récupération volontaire"),
            "variable" to Phrases("jour réussi selon l’objectif quotidien respectif", "jours réussis selon l’objectif quotidien respectif"),
        ),
    )

    private fun assertPhrase(text: String, phrase: Phrases, singular: Boolean, label: String) {
        if (singular) {
            assertTrue("$label expected singular: $text", text.contains(phrase.singular))
            assertFalse("$label used plural: $text", text.contains(phrase.plural))
        } else {
            assertTrue("$label expected plural: $text", text.contains(phrase.plural))
            assertFalse("$label used singular: $text", text.contains(phrase.singular))
        }
    }

    @Test
    fun allSharePlansUseCorrectSingularPluralAndManyInHeadlineAndMetricText() {
        val appearance = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        val old = appearance.all.toMap()
        val fixedHistory = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(2_000))
        val highHistory = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(20_000), today.minusDays(2_000))
        val dynamicHistory = StreakGoalHistory.of(StreakGoalSettings.stepsDynamic(15_000), today.minusDays(2_000))
        fun observations(offsets: List<Int>, low: Set<Int> = emptySet()) = offsets.map { offset ->
            val day = today.minusDays(offset.toLong())
            StreakObservation(
                day,
                if (offset in low) 1_000.0 else 13_000.0,
                if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE,
                "band", "cover-$offset",
            )
        }
        fun unbroken(days: Int) = StreakEngine.evaluate(
            fixedHistory, StreakData(observations((0 until days).toList())), today,
        )
        fun retroactive(days: Int) = StreakEngine.evaluate(
            highHistory, StreakData(observations((0 until days).toList())), today, retroactiveFixedGoal = 12_000.0,
        )
        fun paused(days: Int): StreakEvaluation = if (days == 1) {
            // yesterday reached, today paused, day before not reached => 1-day run containing a pause
            StreakEngine.evaluate(
                fixedHistory,
                StreakData(observations(listOf(0, 1, 2), low = setOf(2))),
                today, pauseDates = setOf(today),
            )
        } else {
            // 3 reached days with a pause between them
            StreakEngine.evaluate(
                fixedHistory,
                StreakData(observations(listOf(0, 1, 3, 4), low = setOf(4))),
                today, pauseDates = setOf(today.minusDays(2)),
            )
        }
        fun variable(days: Int): StreakEvaluation {
            val offsets = (0 until days).toList()
            val goals = offsets.associate { today.minusDays(it.toLong()) to 12_000 }
            return StreakEngine.evaluate(
                dynamicHistory, StreakData(observations(offsets), dynamicStepGoals = goals), today,
            )
        }
        val zeroEvaluation = StreakEngine.evaluate(
            fixedHistory, StreakData(observations(listOf(0), low = setOf(0))), today,
        )
        try {
            for (tag in listOf("de", "en", "es", "fr")) {
                assertTrue(appearance.edit().putString("language", tag).commit())
                val localized = AppLanguageSettings.wrap(base)
                val phrases = expected.getValue(tag)
                val pluralIds = mapOf(
                    "unbroken" to R.plurals.gm_streak_share_unbroken,
                    "retroactive" to R.plurals.gm_streak_share_retroactive,
                    "paused" to R.plurals.gm_streak_share_paused,
                    "variable" to R.plurals.gm_streak_share_variable,
                )
                for ((name, id) in pluralIds) {
                    val phrase = phrases.getValue(name)
                    // 0, 1, several, and CLDR "many" (1,000,000); FR 0 must select singular.
                    for (count in listOf(0, 1, 3, 1_000_000)) {
                        val singular = count == 1 || (tag == "fr" && count == 0)
                        val text = if (name == "unbroken" || name == "retroactive") {
                            localized.resources.getQuantityString(id, count, "12.000")
                        } else localized.resources.getQuantityString(id, count)
                        assertPhrase(text, phrase, singular, "$tag $name resource count=$count")
                    }
                }
                data class Case(
                    val name: String,
                    val history: StreakGoalHistory,
                    val one: StreakEvaluation,
                    val three: StreakEvaluation,
                )
                val cases = listOf(
                    Case("unbroken", fixedHistory, unbroken(1), unbroken(3)),
                    Case("retroactive", highHistory, retroactive(1), retroactive(3)),
                    Case("paused", fixedHistory, paused(1), paused(3)),
                    Case("variable", dynamicHistory, variable(1), variable(3)),
                )
                for (case in cases) {
                    val phrase = phrases.getValue(case.name)
                    for ((days, evaluation) in listOf(1 to case.one, 3 to case.three)) {
                        val plan = GamificationSharePlanner.planStreak(evaluation, case.history)
                        assertEquals("$tag ${case.name} days", days, plan.days)
                        when (case.name) {
                            "unbroken" -> assertTrue("$tag unbroken plan", plan.unbrokenFixedGoal)
                            "retroactive" -> assertTrue("$tag retroactive plan", plan.retroactive)
                            "paused" -> assertTrue("$tag paused plan", plan.containsPause)
                            "variable" -> assertTrue("$tag variable plan", plan.variableGoal)
                        }
                        val content = GamificationFormatting.streakShareContent(localized, evaluation, case.history)
                        assertPhrase(content.headline, phrase, days == 1, "$tag ${case.name} $days headline")
                        assertPhrase(content.metricText, phrase, days == 1, "$tag ${case.name} $days metricText")
                        if (case.name != "unbroken") {
                            assertTrue(
                                "$tag ${case.name} $days metricText must start with day count: ${content.metricText}",
                                content.metricText.startsWith("$days "),
                            )
                        }
                        if (days == 1) {
                            var width = 0
                            var height = 0
                            var colors = 0
                            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                                val bitmap = GamificationShareImage.renderStreak(localized, content)
                                width = bitmap.width; height = bitmap.height
                                val seen = HashSet<Int>()
                                for (gy in 0 until 12) for (gx in 0 until 12) {
                                    val x = (bitmap.width * (2 * gx + 1)) / 24
                                    val y = (bitmap.height * (2 * gy + 1)) / 24
                                    if (x in 0 until bitmap.width && y in 0 until bitmap.height) seen += bitmap.getPixel(x, y)
                                }
                                colors = seen.size
                                bitmap.recycle()
                            }
                            assertTrue("$tag ${case.name} 1-day poster size ${width}x$height", width > 0 && height > 0)
                            assertTrue("$tag ${case.name} 1-day poster appears blank", colors > 1)
                        }
                    }
                }
                val zeroPlan = GamificationSharePlanner.planStreak(zeroEvaluation, fixedHistory)
                assertEquals(0, zeroPlan.days)
                val zeroContent = GamificationFormatting.streakShareContent(localized, zeroEvaluation, fixedHistory)
                assertEquals(localized.getString(R.string.gm_streak_share_none), zeroContent.metricText)
                var zw = 0
                var zh = 0
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val bitmap = GamificationShareImage.renderStreak(localized, zeroContent)
                    zw = bitmap.width; zh = bitmap.height
                    bitmap.recycle()
                }
                assertTrue("$tag zero-day poster size ${zw}x$zh", zw > 0 && zh > 0)
            }
        } finally {
            appearance.edit().clear().apply {
                old.forEach { (key, value) ->
                    when (value) {
                        is String -> putString(key, value)
                        is Boolean -> putBoolean(key, value)
                        is Int -> putInt(key, value)
                        is Long -> putLong(key, value)
                        is Float -> putFloat(key, value)
                    }
                }
            }.commit()
        }
    }
}

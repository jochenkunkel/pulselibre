package de.pulselibre.gamification

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppLanguageSettings
import de.pulselibre.DialogTestSupport
import de.pulselibre.FileProviderTestIsolation
import de.pulselibre.MainActivity
import de.pulselibre.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class StreakSummaryViewInstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private lateinit var store: GamificationStore
    private lateinit var port: FakeGamificationReadPort
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 25)
    private val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before fun setUp() {
        FileProviderTestIsolation.resetCacheForTest()
        context = GamificationTestContext(base)
        store = GamificationStore(context)
        port = FakeGamificationReadPort()
    }

    @After fun tearDown() {
        context.clear()
        FileProviderTestIsolation.resetCacheForTest()
    }

    private fun controller() = GamificationController(store, port, { zone }, { nowMs })
    private fun steps(days: Int = 370) = (0 until days).associate { offset ->
        today.minusDays(offset.toLong()) to 12_000.0 as Double?
    }
    private fun data(steps: Map<LocalDate, Double?>): GamificationSourceData = GamificationSourceData(
        activities = emptyList(),
        dailySteps = steps.mapValues { (day, value) ->
            GamificationDailyValue(
                value,
                when {
                    value == null -> DayCompleteness.UNKNOWN
                    day == today -> DayCompleteness.PARTIAL
                    else -> DayCompleteness.COMPLETE
                },
            )
        },
    )

    private fun waitFor(timeoutMs: Long = 8_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(30)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test fun rendersVerified370DayStreakAndUnknownDayProvisionalState() {
        port.data = data(steps())
        assertTrue(controller().configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val view = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.set(StreakSummaryView(base, controller()))
            view.get().refresh()
        }
        waitFor {
            var text = ""
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                text = view.get().findViewWithTag<android.widget.TextView>("streak_summary_number")?.text?.toString().orEmpty()
            }
            text == "370"
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = view.get()
            assertEquals(android.view.View.VISIBLE, v.visibility)
            val number = v.findViewWithTag<android.widget.TextView>("streak_summary_number").text.toString()
            assertEquals("370", number)
            val goal = v.findViewWithTag<android.widget.TextView>("streak_summary_goal").text.toString()
            assertTrue(goal.contains(GamificationFormatting.integer(base, 12_000)))
            val todayText = v.findViewWithTag<android.widget.TextView>("streak_summary_today").text.toString()
            assertEquals(base.getString(R.string.gm_streak_today_reached), todayText)
            val record = v.findViewWithTag<android.widget.TextView>("streak_summary_record").text.toString()
            assertTrue(record.contains(GamificationFormatting.integer(base, 370)))
            val badge = v.findViewWithTag<android.widget.TextView>("streak_summary_badge").text.toString()
            assertTrue(badge.contains("500"))
            assertTrue(v.findViewWithTag<android.view.View>("streak_summary_share") is android.widget.Button)
            assertEquals(1, v.findViewWithTag<android.view.View>("streak_summary_provisional").visibility.let { if (it == android.view.View.GONE) 1 else 0 })
        }

        // Unknown day breaks verified continuity; card shows provisional warning and no invented streak.
        port.data = data(steps() - today.minusDays(5))
        InstrumentationRegistry.getInstrumentation().runOnMainSync { view.get().refresh() }
        waitFor {
            var text = ""
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                text = view.get().findViewWithTag<android.widget.TextView>("streak_summary_number")?.text?.toString().orEmpty()
            }
            text == "5"
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = view.get()
            assertEquals("5", v.findViewWithTag<android.widget.TextView>("streak_summary_number").text.toString())
            val provisional = v.findViewWithTag<android.widget.TextView>("streak_summary_provisional")
            assertEquals(android.view.View.VISIBLE, provisional.visibility)
            assertEquals(base.getString(R.string.gm_streak_provisional), provisional.text.toString())
        }
    }

    @Test fun hidesWhenHomeDisplayOrStreaksDisabledAndShowsNoCorruptStateAsZero() {
        port.data = data(steps(3))
        val state = (controller().loadState() as GamificationOutcome.Success).value
        assertTrue(store.save(state.copy(preferences = state.preferences.copy(showOnHome = false))))
        val view = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.set(StreakSummaryView(base, controller()))
            view.get().refresh()
        }
        waitFor {
            var gone = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync { gone = view.get().visibility == android.view.View.GONE }
            gone
        }

        assertTrue(store.save(state.copy(preferences = state.preferences.copy(showOnHome = true, streaksEnabled = false))))
        InstrumentationRegistry.getInstrumentation().runOnMainSync { view.get().refresh() }
        waitFor {
            var gone = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync { gone = view.get().visibility == android.view.View.GONE }
            gone
        }

        // Corrupt state shows an explicit error, never "0 days".
        context.getSharedPreferences(GamificationStore.STORE, Context.MODE_PRIVATE).edit()
            .putString(GamificationStore.key(0), "{broken").commit()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { view.get().refresh() }
        waitFor {
            var errorShown = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val texts = ArrayList<String>()
                fun collect(v: android.view.View) {
                    if (v is android.widget.TextView) texts += v.text.toString()
                    if (v is android.view.ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
                }
                collect(view.get())
                errorShown = texts.any { it.startsWith(base.getString(R.string.gm_load_error, "").substringBefore(":")) }
            }
            errorShown
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertFalse(view.get().findViewWithTag<android.widget.TextView>("streak_summary_number")?.text?.toString() == "0")
            assertEquals(android.view.View.GONE,
                view.get().findViewWithTag<android.view.View>("streak_summary_share").visibility)
        }
    }
    @Test fun showsExplicitRetroactiveFixedGoalAndMarksEvaluation() {
        port.data = data((0 until 10).associate { offset -> today.minusDays(offset.toLong()) to 10_000.0 as Double? })
        val primary = controller()
        assertTrue(primary.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(15_000), effectiveFrom = today.minusDays(100)
        ) is GamificationOutcome.Success)
        assertTrue(primary.setRetroactiveFixedGoal(StreakMetric.STEPS, 10_000.0) is GamificationOutcome.Success)
        val view = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.set(StreakSummaryView(base, controller()))
            view.get().refresh()
        }
        waitFor {
            var text = ""
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                text = view.get().findViewWithTag<android.widget.TextView>("streak_summary_number")?.text?.toString().orEmpty()
            }
            text == "10"
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = view.get()
            val goal = v.findViewWithTag<android.widget.TextView>("streak_summary_goal").text.toString()
            assertTrue(goal.contains(GamificationFormatting.goalDisplay(base, StreakMetric.STEPS, 10_000.0)))
            val note = v.findViewWithTag<android.widget.TextView>("streak_summary_provisional")
            assertEquals(android.view.View.VISIBLE, note.visibility)
            assertEquals(base.getString(R.string.gm_streak_retroactive), note.text.toString())
        }
    }


    @Test fun newCardShowsRingWeekTilesLegendAndCompactActions() {
        val values = (0 until 7).associate { offset ->
            val day = today.minusDays(offset.toLong())
            day to (if (offset == 0) 6_000.0 else 13_000.0)
        }
        port.data = data(values)
        assertTrue(controller().configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val view = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.set(StreakSummaryView(base, controller()))
            view.get().refresh()
        }
        waitFor {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ready = view.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString() == "6"
            }
            ready
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = view.get()
            assertEquals(base.getString(R.string.gm_streak_today_open) + " · " + GamificationFormatting.progressToday(base, StreakMetric.STEPS, 6_000.0, 12_000.0),
                v.findViewWithTag<TextView>("streak_summary_today").text.toString())
            assertEquals("6", v.findViewWithTag<TextView>("streak_summary_number").text.toString())
            assertTrue(v.findViewWithTag<TextView>("streak_summary_goal").text.toString().contains(GamificationFormatting.integer(base, 12_000)))
            assertTrue(v.findViewWithTag<TextView>("streak_summary_phrase").text.toString().isNotBlank())
            val value6k = GamificationFormatting.integer(base, 6_000)
            val goal12k = GamificationFormatting.integer(base, 12_000)
            val ringDesc = v.findViewWithTag<android.view.View>("streak_summary_ring").contentDescription.toString()
            assertTrue("ring must show actual value and goal: $ringDesc", ringDesc.contains(value6k) && ringDesc.contains(goal12k))
            assertTrue("open ring must not claim reached: $ringDesc", !ringDesc.contains(base.getString(R.string.gm_streak_today_reached)))
            assertEquals(value6k, v.findViewWithTag<TextView>("streak_summary_ring_value").text.toString())
            assertEquals(base.getString(R.string.gm_streak_unit_steps), v.findViewWithTag<TextView>("streak_summary_ring_unit").text.toString())
            assertEquals(base.getString(R.string.gm_streak_ring_goal, goal12k), v.findViewWithTag<TextView>("streak_summary_ring_goal").text.toString())

            for (offset in 6 downTo 0) {
                val day = today.minusDays(offset.toLong())
                val tile = v.findViewWithTag<android.view.View>("streak_day_$day")
                assertNotNull("missing day tile $day", tile)
                val description = tile!!.contentDescription.toString()
                assertTrue(description.contains(GamificationFormatting.formatDate(base, day)))
                if (offset == 0) {
                    assertTrue(description.contains(base.getString(R.string.ov_today_word)))
                    assertTrue(description.contains(base.getString(R.string.gm_streak_today_open)))
                } else {
                    assertTrue(description.contains(base.getString(R.string.gm_streak_day_reached)))
                }
            }
            val legend = v.findViewWithTag<TextView>("streak_summary_legend")
            assertNotNull(legend)
            assertTrue(legend!!.text.toString().contains("✓") && legend.text.contains("–"))
            val share = v.findViewWithTag<android.view.View>("streak_summary_share")
            val settings = v.findViewWithTag<android.view.View>("streak_summary_settings")
            val details = v.findViewWithTag<android.view.View>("streak_summary_details")
            assertTrue(share is android.widget.Button && share.isClickable && share.contentDescription.toString().isNotBlank())
            assertTrue(settings is android.widget.Button && settings.isClickable && settings.contentDescription.toString().isNotBlank())
            assertTrue(details is android.widget.Button && details.isClickable)
        }
    }

    @Test fun newCardClampsOverGoalAndShowsReachedOnlyForReachedToday() {
        val values = (0 until 7).associate { offset -> today.minusDays(offset.toLong()) to 20_000.0 }
        port.data = data(values)
        assertTrue(controller().configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val view = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.set(StreakSummaryView(base, controller()))
            view.get().refresh()
        }
        waitFor {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ready = view.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString() == "7"
            }
            ready
        }
        val eval = (controller().loadHomeStreak() as GamificationOutcome.Success).value.primaryStreak!!.evaluation
        assertEquals(1f, StreakCardModel.progressFraction(eval)!!, 0.0f)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = view.get()
            assertEquals(base.getString(R.string.gm_streak_today_reached),
                v.findViewWithTag<TextView>("streak_summary_today").text.toString())
            val ringDesc = v.findViewWithTag<android.view.View>("streak_summary_ring").contentDescription.toString()
            assertTrue(ringDesc.contains(GamificationFormatting.integer(base, 20_000)) && ringDesc.contains(GamificationFormatting.integer(base, 12_000)))
            assertEquals(GamificationFormatting.integer(base, 20_000), v.findViewWithTag<TextView>("streak_summary_ring_value").text.toString())
            assertEquals(base.resources.getQuantityString(R.plurals.gm_streak_phrase_in_a_row, 7),
                v.findViewWithTag<TextView>("streak_summary_phrase").text.toString())
        }
    }

    @Test fun newCardShowsUnknownPausedAndMissingGoalOffsetsWithoutFakeSuccess() {
        // Unknown today: value is not reliable, ring must stay empty and status must stay unknown.
        port.data = GamificationSourceData(dailySteps = mapOf(
            today to GamificationDailyValue(null, DayCompleteness.UNKNOWN),
            today.minusDays(1) to GamificationDailyValue(13_000.0, DayCompleteness.COMPLETE),
        ))
        val setup = controller()
        assertTrue(setup.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val view = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.set(StreakSummaryView(base, setup))
            view.get().refresh()
        }
        waitFor {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val v = view.get()
                ready = v.findViewWithTag<TextView>("streak_summary_today")?.text?.toString() == base.getString(R.string.gm_streak_today_unknown)
            }
            ready
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = view.get()
            assertEquals("–", v.findViewWithTag<TextView>("streak_summary_ring_value").text.toString())
            val ringDesc = v.findViewWithTag<android.view.View>("streak_summary_ring").contentDescription.toString()
            assertTrue(ringDesc.contains(base.getString(R.string.gm_streak_today_unknown)))
            assertEquals(android.view.View.VISIBLE, v.findViewWithTag<TextView>("streak_summary_provisional").visibility)
            assertTrue(v.findViewWithTag<TextView>("streak_summary_phrase").text.toString().isNotBlank())
        }

        // Missing goal (dynamic rule, no daily goal data) must not invent a goal or ring fill.
        port.data = GamificationSourceData(dailySteps = mapOf(
            today to GamificationDailyValue(13_000.0, DayCompleteness.PARTIAL),
            today.minusDays(1) to GamificationDailyValue(13_000.0, DayCompleteness.COMPLETE),
        ))
        val dynamic = controller()
        assertTrue(dynamic.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsDynamic(15_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val missingGoalView = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            missingGoalView.set(StreakSummaryView(base, dynamic))
            missingGoalView.get().refresh()
        }
        waitFor {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ready = missingGoalView.get().findViewWithTag<TextView>("streak_summary_today")?.text?.toString() ==
                    base.getString(R.string.gm_streak_today_unknown)
            }
            ready
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = missingGoalView.get()
            assertTrue(v.findViewWithTag<TextView>("streak_summary_goal").text.toString().contains("–"))
            assertEquals(base.getString(R.string.gm_streak_ring_goal, "–"),
                v.findViewWithTag<TextView>("streak_summary_ring_goal").text.toString())
            assertTrue(v.findViewWithTag<android.view.View>("streak_summary_ring").contentDescription.toString()
                .contains(base.getString(R.string.gm_streak_today_unknown)))
        }

        // Paused day is neutral: ring must not show success and phrase must not claim "in a row" with a pause.
        port.data = data((0 until 7).associate { offset -> today.minusDays(offset.toLong()) to 13_000.0 })
        val paused = controller()
        assertTrue(paused.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        assertTrue(paused.setPaused(today.minusDays(2), true) is GamificationOutcome.Success)
        val pausedView = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            pausedView.set(StreakSummaryView(base, paused))
            pausedView.get().refresh()
        }
        waitFor {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val v = pausedView.get()
                ready = v.findViewWithTag<TextView>("streak_summary_phrase")?.text?.toString() == base.getString(R.string.gm_streak_phrase_paused) &&
                    v.findViewWithTag<TextView>("streak_summary_number")?.text?.toString()?.isNotBlank() == true
            }
            ready
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = pausedView.get()
            val pausedDay = today.minusDays(2)
            val pausedTile = v.findViewWithTag<android.view.View>("streak_day_$pausedDay")
            assertNotNull(pausedTile)
            assertTrue(pausedTile!!.contentDescription.toString().contains(base.getString(R.string.gm_streak_paused)))
        }
    }

    @Test fun newCardUsesSingularSuccessPhraseForRetroactiveOneDay() {
        port.data = data(mapOf(today to 10_000.0))
        val retro = controller()
        assertTrue(retro.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(15_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        assertTrue(retro.setRetroactiveFixedGoal(StreakMetric.STEPS, 10_000.0) is GamificationOutcome.Success)
        val view = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.set(StreakSummaryView(base, retro))
            view.get().refresh()
        }
        waitFor {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ready = view.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString() == "1"
            }
            ready
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = view.get()
            assertEquals(base.getString(R.string.gm_streak_day),
                v.findViewWithTag<TextView>("streak_summary_unit").text.toString())
            assertEquals(base.getString(R.string.gm_streak_phrase_success_day),
                v.findViewWithTag<TextView>("streak_summary_phrase").text.toString())
        }
    }

    @Test fun newCardUsesSingularDayAndPluralDays() {
        port.data = data(mapOf(today to 13_000.0))
        val one = controller()
        assertTrue(one.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val view = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view.set(StreakSummaryView(base, one))
            view.get().refresh()
        }
        waitFor {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ready = view.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString() == "1"
            }
            ready
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertEquals(base.getString(R.string.gm_streak_day),
                view.get().findViewWithTag<TextView>("streak_summary_unit").text.toString())
            assertEquals(base.resources.getQuantityString(R.plurals.gm_streak_record, 1, 1),
                view.get().findViewWithTag<TextView>("streak_summary_record").text.toString())
        }

        port.data = data((0 until 2).associate { offset -> today.minusDays(offset.toLong()) to 13_000.0 })
        InstrumentationRegistry.getInstrumentation().runOnMainSync { view.get().refresh() }
        waitFor {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ready = view.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString() == "2"
            }
            ready
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertEquals(base.getString(R.string.gm_streak_days),
                view.get().findViewWithTag<TextView>("streak_summary_unit").text.toString())
            assertEquals(base.resources.getQuantityString(R.plurals.gm_streak_record, 2, 2),
                view.get().findViewWithTag<TextView>("streak_summary_record").text.toString())
        }

        port.data = data(mapOf(today to 0.0))
        InstrumentationRegistry.getInstrumentation().runOnMainSync { view.get().refresh() }
        waitFor {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ready = view.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString() == "0"
            }
            ready
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val v = view.get()
            assertEquals("0", v.findViewWithTag<TextView>("streak_summary_number").text.toString())
            assertEquals(base.getString(R.string.gm_streak_days),
                v.findViewWithTag<TextView>("streak_summary_unit").text.toString())
            assertEquals(base.resources.getQuantityString(R.plurals.gm_streak_record, 0, 0),
                v.findViewWithTag<TextView>("streak_summary_record").text.toString())
            assertEquals("", v.findViewWithTag<TextView>("streak_summary_phrase").text.toString())
        }
    }

    @Test fun recordLinePluralizesZeroOneAndManyDaysInAllFourLocales() {
        val expectedByTag = mapOf(
            "de" to Triple("Persönlicher Rekord: 0 Tage", "Persönlicher Rekord: 1 Tag", "Persönlicher Rekord: 3 Tage"),
            "en" to Triple("Personal record: 0 days", "Personal record: 1 day", "Personal record: 3 days"),
            "es" to Triple("Récord personal: 0 días", "Récord personal: 1 día", "Récord personal: 3 días"),
            // French CLDR selects the singular ("one") category for 0 and 1, plural for >=2.
            "fr" to Triple("Record personnel : 0 jour", "Record personnel : 1 jour", "Record personnel : 3 jours"),
        )
        for ((language, expected) in expectedByTag) {
            val configuration = Configuration(base.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(language))
            }
            val localized = base.createConfigurationContext(configuration)
            listOf(0 to expected.first, 1 to expected.second, 3 to expected.third).forEach { (count, text) ->
                assertEquals("$language count=$count", text,
                    localized.resources.getQuantityString(R.plurals.gm_streak_record, count, count))
            }
        }
    }

    @Test fun renderedCardDetailAndShareUseCorrectDayPluralsAndSpanishSingularPhrase() {
        val appearance = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        val oldAppearance = appearance.all.toMap()
        val units1 = mapOf("de" to "Tag", "en" to "day", "es" to "día", "fr" to "jour")
        val units0 = mapOf("de" to "Tage", "en" to "days", "es" to "días", "fr" to "jour")
        val units3 = mapOf("de" to "Tage", "en" to "days", "es" to "días", "fr" to "jours")
        val phrases1 = mapOf("de" to "in Folge", "en" to "in a row", "es" to "seguido", "fr" to "d’affilée")
        val phrases3 = mapOf("de" to "in Folge", "en" to "in a row", "es" to "seguidos", "fr" to "d’affilée")
        val records0 = mapOf(
            "de" to "Persönlicher Rekord: 0 Tage", "en" to "Personal record: 0 days",
            "es" to "Récord personal: 0 días", "fr" to "Record personnel : 0 jour",
        )
        val records1 = mapOf(
            "de" to "Persönlicher Rekord: 1 Tag", "en" to "Personal record: 1 day",
            "es" to "Récord personal: 1 día", "fr" to "Record personnel : 1 jour",
        )
        val records3 = mapOf(
            "de" to "Persönlicher Rekord: 3 Tage", "en" to "Personal record: 3 days",
            "es" to "Récord personal: 3 días", "fr" to "Record personnel : 3 jours",
        )
        val hero1 = mapOf(
            "de" to "Tag in Folge", "en" to "day in a row",
            "es" to "día seguido", "fr" to "jour d’affilée",
        )
        val hero3 = mapOf(
            "de" to "Tage in Folge", "en" to "days in a row",
            "es" to "días seguidos", "fr" to "jours d’affilée",
        )
        try {
            assertTrue(controller().configureStreakGoal(
                StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
            ) is GamificationOutcome.Success)
            for (tag in listOf("de", "en", "es", "fr")) {
                assertTrue(appearance.edit().putString("language", tag).commit())
                val localized = AppLanguageSettings.wrap(base)
                val viewRef = AtomicReference<StreakSummaryView>()
                val viewController = controller()
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    viewRef.set(StreakSummaryView(localized, viewController))
                }
                fun waitNumber(expected: String) = waitFor {
                    var value = ""
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        value = viewRef.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString().orEmpty()
                    }
                    value == expected
                }
                fun assertCard(expectedUnit: String, expectedRecord: String, expectedPhrase: String?) {
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        val v = viewRef.get()
                        assertEquals("$tag unit", expectedUnit, v.findViewWithTag<TextView>("streak_summary_unit").text.toString())
                        assertEquals("$tag record", expectedRecord, v.findViewWithTag<TextView>("streak_summary_record").text.toString())
                        assertEquals("$tag phrase", expectedPhrase ?: "", v.findViewWithTag<TextView>("streak_summary_phrase").text.toString())
                    }
                }

                port.data = data(mapOf(today to 13_000.0))
                InstrumentationRegistry.getInstrumentation().runOnMainSync { viewRef.get().refresh() }
                waitNumber("1")
                assertCard(units1.getValue(tag), records1.getValue(tag), phrases1.getValue(tag))

                port.data = data((0 until 3).associate { offset -> today.minusDays(offset.toLong()) to 13_000.0 })
                InstrumentationRegistry.getInstrumentation().runOnMainSync { viewRef.get().refresh() }
                waitNumber("3")
                assertCard(units3.getValue(tag), records3.getValue(tag), phrases3.getValue(tag))

                port.data = data(mapOf(today to 0.0))
                InstrumentationRegistry.getInstrumentation().runOnMainSync { viewRef.get().refresh() }
                waitNumber("0")
                assertCard(units0.getValue(tag), records0.getValue(tag), null)

                // Rendered detail Activity in the same app language must use the same plural rules.
                port.data = data((0 until 3).associate { offset -> today.minusDays(offset.toLong()) to 13_000.0 })
                StreakDetailActivity.controllerFactoryForTest = { controller() }
                ActivityScenario.launch(StreakDetailActivity::class.java).use { scenario ->
                    val deadline = System.currentTimeMillis() + 8_000L
                    var found = false
                    while (System.currentTimeMillis() < deadline && !found) {
                        try {
                            scenario.onActivity { activity ->
                                found = containsText(activity.window.decorView, records3.getValue(tag))
                            }
                        } catch (_: IllegalStateException) { }
                        if (!found) Thread.sleep(30)
                    }
                    assertTrue("$tag detail record line missing: ${records3.getValue(tag)}", found)
                }
                StreakDetailActivity.controllerFactoryForTest = null

                // Rendered share content/posters for 1, 3 and 0 days (FR 0 = singular CLDR).
                fun assertShare(days: Int, expectedHero: String, expectedRecord: String?) {
                    val dataMap = if (days == 0) mapOf(today to 0.0)
                    else (0 until days).associate { offset -> today.minusDays(offset.toLong()) to 13_000.0 }
                    port.data = data(dataMap)
                    val outcome = controller().loadHomeStreak() as GamificationOutcome.Success
                    val primary = outcome.value.primaryStreak!!
                    val content = GamificationFormatting.streakShareContent(
                        localized, primary.evaluation, outcome.value.state.preferences.historyFor(primary.metric),
                    )
                    assertEquals("$tag share unit $days", expectedHero, content.heroUnit)
                    assertEquals("$tag share record $days", expectedRecord, content.recordText)
                    var width = 0
                    var height = 0
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        val bitmap = GamificationShareImage.renderStreak(localized, content)
                        width = bitmap.width
                        height = bitmap.height
                    }
                    assertTrue("$tag share $days bitmap must render", width > 0 && height > 0)
                }
                assertShare(1, hero1.getValue(tag), records1.getValue(tag))
                assertShare(3, hero3.getValue(tag), records3.getValue(tag))
                assertShare(0, units0.getValue(tag), null)

                // Android many-category (1,000,000) for ES/FR uses plural days rather than singular; no missing resource.
                val many = localized.resources.getQuantityString(R.plurals.gm_streak_day_unit, 1_000_000)
                assertEquals("$tag many days", units3.getValue(tag), many)
            }
        } finally {
            StreakDetailActivity.controllerFactoryForTest = null
            appearance.edit().clear().apply {
                oldAppearance.forEach { (key, value) ->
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

    @Test fun homeCardIsVisibleBelowBodyOnOverviewAndHiddenWithoutSpaceOnOtherTabs() {
        val scripted = ScriptedPort(data(steps()))
        val controller = controller(scripted)
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        MainActivity.streakControllerFactoryForTest = { controller }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForScenario(scenario, "card visible on overview") { root ->
                    val card = findTag(root, "streak_summary_view")
                    val number = findTag(root, "streak_summary_number") as? TextView
                    card != null && card.visibility == View.VISIBLE && card.isShown && number?.text?.toString() == "370"
                }
                scenario.onActivity { activity ->
                    val root = activity.window.decorView
                    val card = findTag(root, "streak_summary_view")!!
                    val parent = card.parent as ViewGroup
                    val body = directChildContaining(parent, "body_profile_values_row")
                    val entry = findTag(root, "gamification_entry")
                    assertNotNull("body profile card missing", body)
                    assertNotNull("gamification entry card missing", entry)
                    val index = parent.indexOfChild(card)
                    assertSame("card must follow the body profile card", body, parent.getChildAt(index - 1))
                    assertSame("gamification entry must follow the streak card", entry, parent.getChildAt(index + 1))
                }
                for (tabId in listOf("Verlauf", "Aktivitäten", "Analysen", "Gerät")) {
                    scenario.onActivity { activity ->
                        findTag(activity.window.decorView, "navigation_item_$tabId")!!.performClick()
                    }
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    waitForScenario(scenario, "card hidden on $tabId") { root ->
                        val card = findTag(root, "streak_summary_view")
                        card != null && card.visibility == View.GONE && !card.isShown
                    }
                    scenario.onActivity { activity ->
                        assertFalse("card must not stay visible on tab $tabId",
                            findTag(activity.window.decorView, "streak_summary_view")!!.isShown)
                    }
                }
            }
        } finally {
            MainActivity.streakControllerFactoryForTest = null
        }
    }

    @Test fun lateSuccessfulResultWhileOnDeviceNeverRevealsCardOnDevice() {
        val scripted = ScriptedPort(data(steps()))
        val controller = controller(scripted)
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        scripted.started = started
        scripted.gate = gate
        MainActivity.streakControllerFactoryForTest = { controller }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("initial streak load did not start", started.await(8, TimeUnit.SECONDS))
                scenario.onActivity { activity ->
                    findTag(activity.window.decorView, "navigation_item_Gerät")!!.performClick()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                waitForScenario(scenario, "card hidden while load is still in flight on device") { root ->
                    val card = findTag(root, "streak_summary_view")
                    card != null && card.visibility == View.GONE
                }
                gate.countDown()
                waitForScenario(scenario, "late success load did not finish and discard") { root ->
                    val card = findTag(root, "streak_summary_view") as? StreakSummaryView
                    card != null && card.finishedLoadsForTest >= 1
                }
                scenario.onActivity { activity ->
                    val root = activity.window.decorView
                    val card = findTag(root, "streak_summary_view")!!
                    assertEquals(View.GONE, card.visibility)
                    assertFalse("late result must not show the card on the device tab", card.isShown)
                    assertFalse("stale late success must not be rendered after leaving the overview",
                        (findTag(root, "streak_summary_number") as? TextView)?.text?.toString() == "370")
                    assertNoReservedSpace(root, "device after late success")
                }
            }
        } finally {
            MainActivity.streakControllerFactoryForTest = null
        }
    }

    @Test fun lateErrorResultWhileOnDeviceNeverRevealsCardOnDevice() {
        val scripted = ScriptedPort(data(steps()))
        val controller = controller(scripted)
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        scripted.started = started
        scripted.gate = gate
        scripted.failure = IllegalStateException("synthetic navigation failure")
        MainActivity.streakControllerFactoryForTest = { controller }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("initial streak load did not start", started.await(8, TimeUnit.SECONDS))
                scenario.onActivity { activity ->
                    findTag(activity.window.decorView, "navigation_item_Gerät")!!.performClick()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                gate.countDown()
                waitForScenario(scenario, "late error load did not finish and discard") { root ->
                    val card = findTag(root, "streak_summary_view") as? StreakSummaryView
                    card != null && card.finishedLoadsForTest >= 1
                }
                scenario.onActivity { activity ->
                    val root = activity.window.decorView
                    val card = findTag(root, "streak_summary_view")!!
                    assertEquals(View.GONE, card.visibility)
                    assertFalse("late error must not show the card on the device tab", card.isShown)
                    assertFalse("stale late error must not be rendered after leaving the overview",
                        containsText(root, "IllegalStateException"))
                    assertNoReservedSpace(root, "device after late error")
                }
            }
        } finally {
            MainActivity.streakControllerFactoryForTest = null
        }
    }

    @Test fun returningToOverviewShowsCurrentStateAndDoesNotRevealDisabledCard() {
        val scripted = ScriptedPort(data(steps()))
        val controller = controller(scripted)
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        MainActivity.streakControllerFactoryForTest = { controller }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForScenario(scenario, "card visible on overview") { root ->
                    val card = findTag(root, "streak_summary_view")
                    (findTag(root, "streak_summary_number") as? TextView)?.text?.toString() == "370" &&
                        card?.visibility == View.VISIBLE
                }
                scenario.onActivity { findTag(it.window.decorView, "navigation_item_Gerät")!!.performClick() }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { findTag(it.window.decorView, "navigation_item_Übersicht")!!.performClick() }
                waitForScenario(scenario, "enabled card visible again on overview") { root ->
                    val card = findTag(root, "streak_summary_view")
                    val number = findTag(root, "streak_summary_number") as? TextView
                    card?.visibility == View.VISIBLE && card.isShown && number?.text?.toString() == "370"
                }

                scenario.onActivity { findTag(it.window.decorView, "navigation_item_Gerät")!!.performClick() }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val state = (controller.loadState() as GamificationOutcome.Success).value
                assertTrue(store.save(state.copy(preferences = state.preferences.copy(showOnHome = false))))
                val returnStarted = CountDownLatch(1)
                val returnGate = CountDownLatch(1)
                scripted.started = returnStarted
                scripted.gate = returnGate
                val callsBeforeReturn = scripted.calls.get()
                scenario.onActivity { findTag(it.window.decorView, "navigation_item_Übersicht")!!.performClick() }
                assertTrue("overview refresh did not start after returning", returnStarted.await(8, TimeUnit.SECONDS))
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertEquals("disabled card must not flash visible while the overview refresh is pending",
                        View.GONE, findTag(activity.window.decorView, "streak_summary_view")!!.visibility)
                }
                returnGate.countDown()
                waitForScenario(scenario, "disabled card stays hidden after returning to overview") { root ->
                    val card = findTag(root, "streak_summary_view")
                    card != null && card.visibility == View.GONE && scripted.calls.get() > callsBeforeReturn
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertEquals(View.GONE, findTag(activity.window.decorView, "streak_summary_view")!!.visibility)
                }
            }
        } finally {
            MainActivity.streakControllerFactoryForTest = null
        }
    }

    @Test fun eachDisableFlagKeepsCardHiddenAcrossTabsAndActivityRestart() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        for (flag in listOf("gamificationEnabled", "streaksEnabled", "showOnHome")) {
            val isolated = GamificationTestContext(base)
            try {
                val isolatedStore = GamificationStore(isolated)
                val scripted = ScriptedPort(data(steps()))
                val controller = GamificationController(isolatedStore, scripted, { zone }, { nowMs })
                assertTrue(controller.configureStreakGoal(
                    StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000),
                    effectiveFrom = today.minusDays(400),
                ) is GamificationOutcome.Success)
                val state = (controller.loadState() as GamificationOutcome.Success).value
                val disabled = when (flag) {
                    "gamificationEnabled" -> state.preferences.copy(gamificationEnabled = false)
                    "streaksEnabled" -> state.preferences.copy(streaksEnabled = false)
                    else -> state.preferences.copy(showOnHome = false)
                }
                assertTrue(isolatedStore.save(state.copy(preferences = disabled)))
                MainActivity.streakControllerFactoryForTest = { controller }
                val portCalled = flag == "showOnHome"
                fun stageGate(): CountDownLatch {
                    val started = CountDownLatch(1)
                    val gate = CountDownLatch(1)
                    scripted.started = started
                    scripted.gate = gate
                    return gate
                }
                fun waitForCompleted(scenario: ActivityScenario<MainActivity>, minimum: Int, label: String) {
                    waitForScenario(scenario, label) { root ->
                        val card = findTag(root, "streak_summary_view") as? StreakSummaryView
                        card != null && card.completedLoadsForTest >= minimum && card.isLoadIdleForTest
                    }
                }
                fun assertHidden(scenario: ActivityScenario<MainActivity>, label: String) {
                    scenario.onActivity { activity ->
                        val root = activity.window.decorView
                        val card = findTag(root, "streak_summary_view")!!
                        assertEquals("$flag=false must hide the card ($label)", View.GONE, card.visibility)
                        assertFalse("$flag=false card must not be shown ($label)", card.isShown)
                        assertNoReservedSpace(root, "$flag=false $label")
                    }
                }
                fun currentCompleted(scenario: ActivityScenario<MainActivity>): Int {
                    var value = -1
                    scenario.onActivity { activity ->
                        value = (findTag(activity.window.decorView, "streak_summary_view") as StreakSummaryView).completedLoadsForTest
                    }
                    return value
                }
                var initialGate: CountDownLatch? = null
                if (portCalled) initialGate = stageGate()
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    waitForScenario(scenario, "$flag=false card exists on overview") { root ->
                        findTag(root, "streak_summary_view") is StreakSummaryView
                    }
                    if (portCalled) {
                        assertTrue("initial blocked load did not start", scripted.started!!.await(8, TimeUnit.SECONDS))
                        scenario.onActivity { activity ->
                            val card = findTag(activity.window.decorView, "streak_summary_view") as StreakSummaryView
                            assertEquals("blocked load must not claim completion", 0, card.completedLoadsForTest)
                        }
                        assertHidden(scenario, "while initial load blocked")
                        initialGate!!.countDown()
                    }
                    waitForCompleted(scenario, 1, "$flag=false initial load did not complete")
                    assertHidden(scenario, "overview")
                    if (!portCalled) assertEquals("disabled short-circuit must not call the read port", 0, scripted.calls.get())
                    val initialCalls = scripted.calls.get()
                    if (portCalled) assertTrue("initial load must call the read port", initialCalls >= 1)

                    scenario.onActivity { activity ->
                        findTag(activity.window.decorView, "navigation_item_Gerät")!!.performClick()
                    }
                    instrumentation.waitForIdleSync()
                    assertEquals("other tabs must not trigger a streak load", initialCalls, scripted.calls.get())

                    val completedBeforeReturn = currentCompleted(scenario)
                    val returnGate = if (portCalled) stageGate() else null
                    scenario.onActivity { activity ->
                        findTag(activity.window.decorView, "navigation_item_Übersicht")!!.performClick()
                    }
                    instrumentation.waitForIdleSync()
                    if (portCalled) {
                        assertTrue("return load did not block", scripted.started!!.await(8, TimeUnit.SECONDS))
                        scenario.onActivity { activity ->
                            val card = findTag(activity.window.decorView, "streak_summary_view") as StreakSummaryView
                            assertEquals("return load must not reuse stale completion", completedBeforeReturn, card.completedLoadsForTest)
                        }
                        assertHidden(scenario, "while return load blocked")
                        returnGate!!.countDown()
                    }
                    waitForCompleted(scenario, completedBeforeReturn + 1, "$flag=false return load did not complete")
                    assertHidden(scenario, "after tab return")
                    if (portCalled) {
                        assertEquals("returning to overview triggers exactly one refresh", initialCalls + 1, scripted.calls.get())
                    } else {
                        assertEquals("disabled short-circuit must not call the read port on tab return",
                            initialCalls, scripted.calls.get())
                    }

                    val callsBeforeRestart = scripted.calls.get()
                    val restartGate = if (portCalled) stageGate() else null
                    scenario.recreate()
                    waitForScenario(scenario, "$flag=false card exists after restart") { root ->
                        findTag(root, "streak_summary_view") is StreakSummaryView
                    }
                    if (portCalled) {
                        assertTrue("post-recreate load did not block", scripted.started!!.await(8, TimeUnit.SECONDS))
                        scenario.onActivity { activity ->
                            val card = findTag(activity.window.decorView, "streak_summary_view") as StreakSummaryView
                            assertEquals("new activity starts with fresh completion state", 0, card.completedLoadsForTest)
                        }
                        assertHidden(scenario, "while post-recreate load blocked")
                        restartGate!!.countDown()
                    }
                    waitForCompleted(scenario, 1, "$flag=false post-recreate load did not complete")
                    assertHidden(scenario, "after activity restart")
                    if (portCalled) {
                        assertTrue("post-recreate overview must load the port", scripted.calls.get() > callsBeforeRestart)
                    } else {
                        assertEquals("disabled short-circuit must not call the read port after restart",
                            callsBeforeRestart, scripted.calls.get())
                    }
                }
            } finally {
                MainActivity.streakControllerFactoryForTest = null
                isolated.clear()
            }
        }
    }

    @Test fun otherTabsDoNotTriggerStreakHistoryRefreshes() {
        val scripted = ScriptedPort(data(steps()))
        val controller = controller(scripted)
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        MainActivity.streakControllerFactoryForTest = { controller }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForScenario(scenario, "card visible on overview") { root ->
                    val card = findTag(root, "streak_summary_view")
                    (findTag(root, "streak_summary_number") as? TextView)?.text?.toString() == "370" &&
                        card?.visibility == View.VISIBLE
                }
                waitCallsStable(scripted, 600)
                val baseline = scripted.calls.get()
                for (tabId in listOf("Verlauf", "Aktivitäten", "Analysen", "Gerät")) {
                    scenario.onActivity { findTag(it.window.decorView, "navigation_item_$tabId")!!.performClick() }
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    Thread.sleep(300)
                    assertEquals("tab $tabId must not trigger a streak history load", baseline, scripted.calls.get())
                }
                scenario.onActivity { findTag(it.window.decorView, "navigation_item_Übersicht")!!.performClick() }
                waitForScenario(scenario, "returning to overview refreshed current state") { root ->
                    val card = findTag(root, "streak_summary_view")
                    card?.visibility == View.VISIBLE && scripted.calls.get() > baseline
                }
                assertEquals("returning to overview refreshes exactly once", baseline + 1, scripted.calls.get())
            }
        } finally {
            MainActivity.streakControllerFactoryForTest = null
        }
    }

    @Test fun cardShareSettingsAndDetailsActionsRemainFunctional() {
        val recording = RecordingContext(context)
        val scripted = ScriptedPort(data(steps()))
        val controller = controller(scripted)
        assertTrue(controller.configureStreakGoal(
            StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(400),
        ) is GamificationOutcome.Success)
        val viewRef = AtomicReference<StreakSummaryView>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            viewRef.set(StreakSummaryView(recording, controller))
            viewRef.get().refresh()
        }
        waitFor {
            var text = ""
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                text = viewRef.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString().orEmpty()
            }
            text == "370"
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            viewRef.get().findViewWithTag<View>("streak_summary_details")!!.performClick()
        }
        waitFor {
            recording.started.any { it.component?.className == StreakDetailActivity::class.java.name }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            viewRef.get().findViewWithTag<View>("streak_summary_share")!!.performClick()
        }
        waitFor(timeoutMs = 15_000) {
            recording.started.any { it.action == Intent.ACTION_CHOOSER }
        }

        MainActivity.streakControllerFactoryForTest = { controller }
        GamificationSettingsDialog.controllerFactoryForTest = { controller }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForScenario(scenario, "card visible on overview for settings") { root ->
                    findTag(root, "streak_summary_view")?.visibility == View.VISIBLE
                }
                var settingsTitle = ""
                scenario.onActivity { activity ->
                    settingsTitle = activity.getString(R.string.gm_settings_title)
                    findTag(activity.window.decorView, "streak_summary_settings")!!.performClick()
                }
                val dialog = DialogTestSupport.awaitDialog(settingsTitle)
                InstrumentationRegistry.getInstrumentation().runOnMainSync { dialog.dismiss() }
            }
        } finally {
            MainActivity.streakControllerFactoryForTest = null
            GamificationSettingsDialog.controllerFactoryForTest = null
        }
    }

    @Test fun sharePluralResourcesAndRenderedContentsCoverAllPlansCountsAndLocales() {
        val appearance = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        val oldAppearance = appearance.all.toMap()
        data class Phrase(val singular: String, val plural: String)
        val expected = mapOf(
            "de" to mapOf(
                "unbroken" to Phrase("Tag in Folge – jeden Tag mindestens", "Tage in Folge – jeden Tag mindestens"),
                "retroactive" to Phrase("erfolgreicher Tag rückwirkend mit festem Ziel", "erfolgreiche Tage rückwirkend mit festem Ziel"),
                "paused" to Phrase("erfolgreicher Tag mit freiwilliger Erholungspause", "erfolgreiche Tage mit freiwilliger Erholungspause"),
                "variable" to Phrase("erfolgreicher Tag im jeweiligen Tagesziel", "erfolgreiche Tage im jeweiligen Tagesziel"),
            ),
            "en" to mapOf(
                "unbroken" to Phrase("day in a row – at least", "days in a row – at least"),
                "retroactive" to Phrase("successful day retroactively with fixed goal", "successful days retroactively with fixed goal"),
                "paused" to Phrase("successful day with a voluntary recovery pause", "successful days with a voluntary recovery pause"),
                "variable" to Phrase("successful day under the respective daily goal", "successful days under the respective daily goal"),
            ),
            "es" to mapOf(
                "unbroken" to Phrase("día seguido – al menos", "días seguidos – al menos"),
                "retroactive" to Phrase("día exitoso retroactivo con objetivo fijo", "días exitosos retroactivos con objetivo fijo"),
                "paused" to Phrase("día exitoso con pausa de recuperación voluntaria", "días exitosos con pausa de recuperación voluntaria"),
                "variable" to Phrase("día exitoso con el objetivo diario correspondiente", "días exitosos con el objetivo diario correspondiente"),
            ),
            "fr" to mapOf(
                "unbroken" to Phrase("jour d’affilée – au moins", "jours d’affilée – au moins"),
                "retroactive" to Phrase("jour réussi rétroactivement avec objectif fixe", "jours réussis rétroactivement avec objectif fixe"),
                "paused" to Phrase("jour réussi avec une pause de récupération volontaire", "jours réussis avec une pause de récupération volontaire"),
                "variable" to Phrase("jour réussi selon l’objectif quotidien respectif", "jours réussis selon l’objectif quotidien respectif"),
            ),
        )
        val fixedHistory = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(2_000))
        val highHistory = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(20_000), today.minusDays(2_000))
        val dynamicHistory = StreakGoalHistory.of(StreakGoalSettings.stepsDynamic(15_000), today.minusDays(2_000))
        fun observations(offsets: List<Int>, value: Double = 13_000.0, lowOffsets: Set<Int> = emptySet()) =
            offsets.map { offset ->
                val day = today.minusDays(offset.toLong())
                StreakObservation(day, if (offset in lowOffsets) 1_000.0 else value,
                    if (day == today) DayCompleteness.PARTIAL else DayCompleteness.COMPLETE, "band", "plural-$offset")
            }
        fun unbroken(days: Int) = StreakEngine.evaluate(
            fixedHistory, StreakData(observations((0 until days).toList())), today,
        )
        fun paused(days: Int): StreakEvaluation {
            if (days == 1) {
                // Paused 1-day run: yesterday reached, today paused, day before not reached.
                return StreakEngine.evaluate(
                    fixedHistory,
                    StreakData(observations(listOf(0, 1, 2), lowOffsets = setOf(2))),
                    today,
                    pauseDates = setOf(today),
                )
            }
            // 3-day run with a pause between the reached days.
            return StreakEngine.evaluate(
                fixedHistory,
                StreakData(observations(listOf(0, 1, 3, 4), lowOffsets = setOf(4))),
                today,
                pauseDates = setOf(today.minusDays(2)),
            )
        }
        fun retroactive(days: Int) = StreakEngine.evaluate(
            highHistory, StreakData(observations((0 until days).toList())), today, retroactiveFixedGoal = 12_000.0,
        )
        fun variable(days: Int): StreakEvaluation {
            val offsets = (0 until days).toList()
            val goals = offsets.associate { today.minusDays(it.toLong()) to 12_000 }
            return StreakEngine.evaluate(
                dynamicHistory, StreakData(observations(offsets), dynamicStepGoals = goals), today,
            )
        }
        val zeroEvaluation = StreakEngine.evaluate(fixedHistory, StreakData(observations(listOf(0), value = 5_000.0)), today)
        try {
            for (tag in listOf("de", "en", "es", "fr")) {
                assertTrue(appearance.edit().putString("language", tag).commit())
                val localized = AppLanguageSettings.wrap(base)
                val phrases = expected.getValue(tag)
                // Resource categories incl. 0/1/multiple and CLDR many (1,000,000); FR 0 must select singular.
                val pluralIds = mapOf(
                    "unbroken" to R.plurals.gm_streak_share_unbroken,
                    "retroactive" to R.plurals.gm_streak_share_retroactive,
                    "paused" to R.plurals.gm_streak_share_paused,
                    "variable" to R.plurals.gm_streak_share_variable,
                )
                for ((name, id) in pluralIds) {
                    val phrase = phrases.getValue(name)
                    for (count in listOf(0, 1, 3, 1_000_000)) {
                        val quantity = if (count == 1 || (tag == "fr" && count == 0)) phrase.singular else phrase.plural
                        val wrong = if (quantity == phrase.singular) phrase.plural else phrase.singular
                        val text = if (name == "unbroken" || name == "retroactive") {
                            localized.resources.getQuantityString(id, count, "12.000")
                        } else localized.resources.getQuantityString(id, count)
                        assertTrue("$tag $name resource count=$count: $text", text.contains(quantity))
                        assertFalse("$tag $name resource count=$count used wrong form: $text", text.contains(wrong))
                    }
                }
                data class Case(val name: String, val history: StreakGoalHistory, val evaluation: StreakEvaluation, val twoEvaluation: StreakEvaluation?)
                val cases = listOf(
                    Case("unbroken", fixedHistory, unbroken(1), unbroken(3)),
                    Case("retroactive", highHistory, retroactive(1), retroactive(3)),
                    Case("paused", fixedHistory, paused(1), paused(3)),
                    Case("variable", dynamicHistory, variable(1), variable(3)),
                )
                for (case in cases) {
                    val phrase = phrases.getValue(case.name)
                    for ((days, evaluation) in listOf(1 to case.evaluation, 3 to case.twoEvaluation!!)) {
                        val plan = GamificationSharePlanner.planStreak(evaluation, case.history)
                        assertEquals("$tag ${case.name} plan days", days, plan.days)
                        when (case.name) {
                            "unbroken" -> assertTrue("$tag unbroken plan", plan.unbrokenFixedGoal)
                            "retroactive" -> assertTrue("$tag retroactive plan", plan.retroactive)
                            "paused" -> assertTrue("$tag paused plan", plan.containsPause)
                            "variable" -> assertTrue("$tag variable plan", plan.variableGoal)
                        }
                        val content = GamificationFormatting.streakShareContent(localized, evaluation, case.history)
                        val wanted = if (days == 1) phrase.singular else phrase.plural
                        val wrong = if (days == 1) phrase.plural else phrase.singular
                        assertTrue("$tag ${case.name} $days headline: ${content.headline}", content.headline.contains(wanted))
                        assertFalse("$tag ${case.name} $days headline wrong plural: ${content.headline}", content.headline.contains(wrong))
                        assertTrue("$tag ${case.name} $days metricText: ${content.metricText}", content.metricText.contains(wanted))
                        assertFalse("$tag ${case.name} $days metricText wrong plural: ${content.metricText}", content.metricText.contains(wrong))
                        if (case.name != "unbroken") {
                            assertTrue("$tag ${case.name} $days metricText number prefix: ${content.metricText}",
                                content.metricText.startsWith("$days "))
                        }
                        if (days == 1 || (case.name == "unbroken" && days == 3)) {
                            var width = 0
                            var height = 0
                            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                                val bitmap = GamificationShareImage.renderStreak(localized, content)
                                width = bitmap.width; height = bitmap.height
                                bitmap.recycle()
                            }
                            assertTrue("$tag ${case.name} $days poster must render", width > 0 && height > 0)
                        }
                    }
                }
                val zeroContent = GamificationFormatting.streakShareContent(localized, zeroEvaluation, fixedHistory)
                assertEquals(localized.getString(R.string.gm_streak_share_none), zeroContent.metricText)
                assertEquals(localized.resources.getQuantityString(R.plurals.gm_streak_day_unit, 0), zeroContent.heroUnit)
                var zeroWidth = 0
                var zeroHeight = 0
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val bitmap = GamificationShareImage.renderStreak(localized, zeroContent)
                    zeroWidth = bitmap.width; zeroHeight = bitmap.height
                    bitmap.recycle()
                }
                assertTrue("$tag zero-day poster must render", zeroWidth > 0 && zeroHeight > 0)
            }
        } finally {
            appearance.edit().clear().apply {
                oldAppearance.forEach { (key, value) ->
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

    private fun controller(port: GamificationReadPort) =
        GamificationController(store, port, { zone }, { nowMs })

    private class ScriptedPort(var data: GamificationSourceData) : GamificationReadPort {
        val calls = AtomicInteger()
        @Volatile var gate: CountDownLatch? = null
        @Volatile var started: CountDownLatch? = null
        @Volatile var failure: RuntimeException? = null
        override fun read(
            from: LocalDate, to: LocalDate, zone: ZoneId, today: LocalDate, deviceToday: LocalDate,
        ): GamificationSourceData {
            calls.incrementAndGet()
            started?.countDown()
            gate?.await(10, TimeUnit.SECONDS)
            failure?.let { throw it }
            return data
        }
    }

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        val started = ArrayList<Intent>()
        override fun getApplicationContext(): Context = this
        override fun startActivity(intent: Intent) {
            started += intent
        }
    }

    private fun findTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findTag(root.getChildAt(i), tag)?.let { return it }
        return null
    }

    private fun directChildContaining(root: ViewGroup, tag: String): View? {
        for (i in 0 until root.childCount) if (findTag(root.getChildAt(i), tag) != null) return root.getChildAt(i)
        return null
    }

    private fun containsText(root: View, needle: String): Boolean {
        if (root is TextView && root.text?.contains(needle) == true) return true
        if (root is ViewGroup) for (i in 0 until root.childCount) if (containsText(root.getChildAt(i), needle)) return true
        return false
    }

    private fun assertNoReservedSpace(root: View, label: String) {
        val card = findTag(root, "streak_summary_view")!!
        val parent = card.parent as ViewGroup
        val body = directChildContaining(parent, "body_profile_values_row")!!
        val entry = findTag(root, "gamification_entry")!!
        val margin = (body.layoutParams as? android.widget.LinearLayout.LayoutParams)?.bottomMargin ?: 0
        val gap = entry.top - body.bottom
        assertTrue("$label: hidden card still reserves space (gap=$gap, margin=$margin)", gap in 0..(margin + 1))
    }

    private fun waitCallsStable(port: ScriptedPort, stableMs: Long = 600L) {
        val deadline = System.currentTimeMillis() + 5_000L
        var last = port.calls.get()
        var unchangedSince = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
            val current = port.calls.get()
            if (current != last) {
                last = current
                unchangedSince = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - unchangedSince >= stableMs) return
        }
    }

    private fun waitForScenario(
        scenario: ActivityScenario<MainActivity>,
        message: String,
        timeoutMs: Long = 15_000L,
        condition: (View) -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var ok = false
            try {
                scenario.onActivity { activity -> ok = condition(activity.window.decorView) }
            } catch (_: IllegalStateException) { }
            if (ok) return
            Thread.sleep(40)
        }
        throw AssertionError(message)
    }
}

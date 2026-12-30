package de.pulselibre.gamification

import android.content.Context
import android.content.res.Configuration
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.R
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
        context = GamificationTestContext(base)
        store = GamificationStore(context)
        port = FakeGamificationReadPort()
    }

    @After fun tearDown() { context.clear() }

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
            assertEquals(base.getString(R.string.gm_streak_phrase_in_a_row),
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
}

package de.pulselibre.gamification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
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

}

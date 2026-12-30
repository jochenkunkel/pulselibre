package de.pulselibre.gamification

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.MainActivity
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Independent control-review probes for #1438 / PR #1462 on 089f07e3.
 * Synthetic isolated data only; additive tests, no product-code changes.
 */
@RunWith(AndroidJUnit4::class)
class StreakControlReviewInstrumentedTest {
    private val base: Context get() = ApplicationProvider.getApplicationContext()
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 25)
    private val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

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

    private fun findTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findTag(root.getChildAt(i), tag)?.let { return it }
        return null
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

    /**
     * Two explicitly gated reads: the first is the initial overview load, the second the forced
     * refresh after returning to the overview. A stale result arriving after the return must not
     * make the card visible while the fresh refresh is still in flight.
     */
    private class GatedPort(
        private val payload: GamificationSourceData,
        private val failFirst: Boolean,
    ) : GamificationReadPort {
        val calls = AtomicInteger()
        val firstStarted = CountDownLatch(1)
        val firstRelease = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondRelease = CountDownLatch(1)

        override fun read(
            from: LocalDate,
            to: LocalDate,
            zone: ZoneId,
            today: LocalDate,
            deviceToday: LocalDate,
        ): GamificationSourceData {
            return when (calls.incrementAndGet()) {
                1 -> {
                    firstStarted.countDown()
                    firstRelease.await(10, TimeUnit.SECONDS)
                    if (failFirst) throw IllegalStateException("synthetic stale navigation failure")
                    payload
                }
                2 -> {
                    secondStarted.countDown()
                    secondRelease.await(10, TimeUnit.SECONDS)
                    payload
                }
                else -> payload
            }
        }
    }

    private fun runLateResultAfterReturnProbe(failFirst: Boolean, expectedMessage: String) {
        val isolated = GamificationTestContext(base)
        val store = GamificationStore(isolated)
        val payload = data(steps())
        val port = GatedPort(payload, failFirst)
        val controller = GamificationController(store, port, { zone }, { nowMs })
        assertTrue(
            controller.configureStreakGoal(
                StreakMetric.STEPS,
                true,
                StreakGoalSettings.stepsFixed(12_000),
                effectiveFrom = today.minusDays(400),
            ) is GamificationOutcome.Success,
        )
        MainActivity.streakControllerFactoryForTest = { controller }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("initial streak load did not start", port.firstStarted.await(8, TimeUnit.SECONDS))
                scenario.onActivity { activity ->
                    findTag(activity.window.decorView, "navigation_item_Gerät")!!.performClick()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    findTag(activity.window.decorView, "navigation_item_Übersicht")!!.performClick()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                // Release the stale load only after we are back on the overview and a fresh refresh is pending.
                port.firstRelease.countDown()
                assertTrue("fresh refresh after return did not start", port.secondStarted.await(8, TimeUnit.SECONDS))
                scenario.onActivity { activity ->
                    val card = findTag(activity.window.decorView, "streak_summary_view")!!
                    val number = findTag(activity.window.decorView, "streak_summary_number") as? TextView
                    val root = activity.window.decorView
                    val visible = card.visibility == View.VISIBLE || card.isShown ||
                        (findTag(root, "streak_summary_provisional") as? TextView)?.text?.contains("navigation failure") == true
                    assertFalse("$expectedMessage: stale first result was rendered while fresh refresh is still in flight; " +
                        "visibility=${card.visibility} shown=${card.isShown} number=${number?.text} " +
                        "texts=${collectText(root)}", visible)
                }
                port.secondRelease.countDown()
                waitForScenario(scenario, "fresh refresh after return did not render") { root ->
                    val card = findTag(root, "streak_summary_view")
                    card?.visibility == View.VISIBLE &&
                        (findTag(root, "streak_summary_number") as? TextView)?.text?.toString() == "370"
                }
            }
        } finally {
            port.firstRelease.countDown()
            port.secondRelease.countDown()
            MainActivity.streakControllerFactoryForTest = null
            isolated.clear()
        }
    }

    private fun collectText(root: View): String {
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView && v.text?.isNotBlank() == true) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out.joinToString(" | ")
    }

    @Test
    fun lateSuccessAfterReturningToOverviewMustStayHiddenUntilFreshRefreshCompletes() {
        runLateResultAfterReturnProbe(
            failFirst = false,
            expectedMessage = "late success",
        )
    }

    @Test
    fun lateErrorAfterReturningToOverviewMustStayHiddenUntilFreshRefreshCompletes() {
        // GatedPort throws on the first call; the second fresh call also throws so the fresh error becomes observable.
        runLateResultAfterReturnProbe(
            failFirst = true,
            expectedMessage = "late error",
        )
    }

    @Test
    fun spanishOneDayPhraseAndFrenchZeroDayUnitFollowPluralGrammar() {
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(400))
        val oneDay = StreakEngine.evaluate(
            history,
            StreakData(observations = listOf(
                StreakObservation(today, 13_000.0, DayCompleteness.PARTIAL, "dev", "one-day"),
            )),
            today,
        )
        val plan = GamificationSharePlanner.planStreak(oneDay, history)
        val esConfiguration = Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag("es")) }
        val esContext = base.createConfigurationContext(esConfiguration)
        assertEquals(
            "Spanish phrase for a single day must be singular ('seguido'), not 'seguidos'",
            "seguido",
            StreakCardModel.phrase(esContext, oneDay, plan),
        )

        val isolated = GamificationTestContext(base)
        try {
            val store = GamificationStore(isolated)
            val port = FakeGamificationReadPort(GamificationSourceData())
            val controller = GamificationController(store, port, { zone }, { nowMs })
            assertTrue(
                controller.configureStreakGoal(
                    StreakMetric.STEPS,
                    true,
                    StreakGoalSettings.stepsFixed(12_000),
                    effectiveFrom = today.minusDays(400),
                ) is GamificationOutcome.Success,
            )
            val frConfiguration = Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag("fr")) }
            val frContext = base.createConfigurationContext(frConfiguration)
            val viewRef = AtomicReference<StreakSummaryView>()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                viewRef.set(StreakSummaryView(frContext, controller))
                viewRef.get().refresh()
            }
            val deadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline) {
                var number = ""
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    number = viewRef.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString().orEmpty()
                }
                if (number == "0") break
                Thread.sleep(30)
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val v = viewRef.get()
                assertEquals("0", v.findViewWithTag<TextView>("streak_summary_number").text.toString())
                assertEquals(
                    "French CLDR treats 0 as singular; unit must be 'jour' not 'jours'",
                    "jour",
                    v.findViewWithTag<TextView>("streak_summary_unit").text.toString(),
                )
            }
        } finally {
            isolated.clear()
        }
    }
}

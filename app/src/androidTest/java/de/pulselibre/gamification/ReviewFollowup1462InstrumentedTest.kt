package de.pulselibre.gamification

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppLanguageSettings
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Independent follow-up probes for #1462 on e2eb874b; synthetic isolated data only. */
@RunWith(AndroidJUnit4::class)
class ReviewFollowup1462InstrumentedTest {
    private val base: Context get() = ApplicationProvider.getApplicationContext()
    private val zone: ZoneId = ZoneId.of("UTC")
    private val today: LocalDate = LocalDate.of(2026, 12, 25)
    private val nowMs: Long = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun data(steps: Map<LocalDate, Double?>) = GamificationSourceData(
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

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun withController(block: (Context, GamificationTestContext, GamificationController, FakeGamificationReadPort) -> Unit) {
        val isolated = GamificationTestContext(base)
        try {
            val store = GamificationStore(isolated)
            val port = FakeGamificationReadPort()
            val controller = GamificationController(store, port, { zone }, { nowMs })
            assertTrue(controller.configureStreakGoal(
                StreakMetric.STEPS, true, StreakGoalSettings.stepsFixed(12_000), effectiveFrom = today.minusDays(2_000),
            ) is GamificationOutcome.Success)
            block(isolated, isolated, controller, port)
        } finally {
            isolated.clear()
        }
    }

    @Test
    fun oneDayShareHeadlineAndMetricTextUseSingularFormsInAllLocales() {
        val appearance = base.getSharedPreferences("app_appearance", Context.MODE_PRIVATE)
        val old = appearance.all.toMap()
        try {
            withController { _, _, controller, port ->
                port.data = data(mapOf(today to 13_000.0))
                val pluralPatterns = mapOf(
                    "de" to "Tage in Folge",
                    "en" to "days in a row",
                    "es" to "días seguidos",
                    "fr" to "jours d’affilée",
                )
                for (tag in listOf("de", "en", "es", "fr")) {
                    assertTrue(appearance.edit().putString("language", tag).commit())
                    val localized = AppLanguageSettings.wrap(base)
                    val outcome = controller.loadHomeStreak() as GamificationOutcome.Success
                    val primary = outcome.value.primaryStreak!!
                    val content = GamificationFormatting.streakShareContent(
                        localized, primary.evaluation, outcome.value.state.preferences.historyFor(primary.metric),
                    )
                    val plural = pluralPatterns.getValue(tag)
                    assertFalse("$tag share headline must not use plural for 1 day: ${content.headline}",
                        content.headline.contains(plural))
                    assertFalse("$tag share metric text must not use plural for 1 day: ${content.metricText}",
                        content.metricText.contains(plural))
                    var width = 0
                    var height = 0
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        val bitmap = GamificationShareImage.renderStreak(localized, content)
                        width = bitmap.width; height = bitmap.height
                    }
                    assertTrue("$tag share poster did not render", width > 0 && height > 0)
                }
            }
        } finally {
            appearance.edit().clear().apply { old.forEach { (k, v) -> when (v) {
                is String -> putString(k, v); is Boolean -> putBoolean(k, v); is Int -> putInt(k, v)
                is Long -> putLong(k, v); is Float -> putFloat(k, v)
            } } }.commit()
        }
    }

    @Test
    fun approvedCardStillContainsRingWeekTilesLegendAndCompactActions() {
        withController { _, _, controller, port ->
            port.data = data((0 until 370).associate { offset ->
                today.minusDays(offset.toLong()) to (12_000.0 as Double?)
            })
            val viewRef = AtomicReference<StreakSummaryView>()
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync {
                viewRef.set(StreakSummaryView(base, controller))
                viewRef.get().refresh()
            }
            val deadline = System.currentTimeMillis() + 8_000L
            var number = ""
            while (System.currentTimeMillis() < deadline) {
                instrumentation.runOnMainSync {
                    number = viewRef.get().findViewWithTag<TextView>("streak_summary_number")?.text?.toString().orEmpty()
                }
                if (number == "370") break
                Thread.sleep(30)
            }
            assertEquals("streak card did not render 370", "370", number)
            instrumentation.runOnMainSync {
                val root = viewRef.get()
                assertNotNull("progress ring missing", root.findViewWithTag<View>("streak_summary_ring"))
                assertEquals("seven week tiles missing",
                    7, descendants(root).count { it.tag?.toString()?.startsWith("streak_day_") == true })
                assertNotNull("legend missing", root.findViewWithTag<View>("streak_summary_legend"))
                assertNotNull("share action missing", root.findViewWithTag<View>("streak_summary_share"))
                assertNotNull("settings action missing", root.findViewWithTag<View>("streak_summary_settings"))
                assertNotNull("details action missing", root.findViewWithTag<View>("streak_summary_details"))
            }
        }
    }
}

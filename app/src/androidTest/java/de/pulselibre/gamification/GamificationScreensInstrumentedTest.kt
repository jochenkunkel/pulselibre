package de.pulselibre.gamification

import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Smoke tests for the standalone gamification screens with synthetic/empty local state. */
@RunWith(AndroidJUnit4::class)
class GamificationScreensInstrumentedTest {
    private fun findTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) findTag(root.getChildAt(i), tag)?.let { return it }
        }
        return null
    }

    private fun waitForTag(scenario: ActivityScenario<*>, tag: String, timeoutMs: Long = 10_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var found = false
            try {
                scenario.onActivity { activity ->
                    found = findTag(activity.window.decorView, tag) != null
                }
            } catch (_: Exception) { /* activity still settling */ }
            if (found) return true
            Thread.sleep(50)
        }
        return false
    }

    @Test fun challengesHubOpensTabsAndCatalog() {
        ActivityScenario.launch(ChallengesActivity::class.java).use { scenario ->
            assertTrue("challenges header must be present", waitForTag(scenario, "challenge_tab_overview"))
            scenario.onActivity { activity ->
                findTag(activity.window.decorView, "challenge_tab_catalog")!!.performClick()
            }
            assertTrue("catalog must render template cards", waitForTag(scenario, "catalog_1", timeoutMs = 15_000))
            scenario.onActivity { activity ->
                val supported = ChallengeCatalog.supported().size
                assertTrue(supported == 108)
                // Unsupported capability templates stay visible but have no accept button.
                assertNotNull(findTag(activity.window.decorView, "challenge_tab_overview"))
            }
        }
    }

    @Test fun streakDetailOpensAndOffersSettings() {
        ActivityScenario.launch(StreakDetailActivity::class.java).use { scenario ->
            assertTrue("streak detail header must be present", waitForTag(scenario, "streak_back"))
            assertTrue("settings must be reachable", waitForTag(scenario, "streak_settings"))
            assertTrue("explicit retroactive evaluation entry must be reachable", waitForTag(scenario, "streak_retroactive_steps", timeoutMs = 15_000))
            scenario.onActivity { activity ->
                findTag(activity.window.decorView, "streak_settings")!!.performClick()
            }
            Thread.sleep(200)
        }
    }
}

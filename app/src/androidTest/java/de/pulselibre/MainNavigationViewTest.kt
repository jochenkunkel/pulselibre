package de.pulselibre

import android.view.View
import android.view.ViewGroup
import de.pulselibre.ui.main.MainNavigationView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The shared tab strip must exist, label all five areas and mark the current one (#64; #792: Aktivitäten, data screen under Gerät). */
@RunWith(AndroidJUnit4::class)
class MainNavigationViewTest {
    private val labels = listOf("Übersicht", "Verlauf", "Aktivitäten", "Analysen", "Gerät")

    private fun all(view: View, out: MutableList<View> = mutableListOf()): List<View> {
        out += view
        if (view is ViewGroup) for (i in 0 until view.childCount) all(view.getChildAt(i), out)
        return out
    }

    @Test fun exportScreenShowsAllFiveTabsWithDataSelected() {
        ActivityScenario.launch(ExportActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val views = all(activity.findViewById(android.R.id.content))
                labels.forEach { label ->
                    val item = views.singleOrNull { it.tag == "navigation_item_$label" }
                    assertNotNull("Tab $label fehlt", item)
                    assertEquals(label, item!!.contentDescription)
                    assertTrue(item.isFocusable)
                }
                assertNull("Daten ist seit #792 kein eigener Reiter", views.singleOrNull { it.tag == "navigation_item_Daten" })
                assertTrue(views.single { it.tag == "navigation_item_Gerät" }.isSelected)
                labels.filter { it != "Gerät" }.forEach {
                    assertFalse(views.single { v -> v.tag == "navigation_item_$it" }.isSelected)
                }
            }
        }
    }

    @Test fun mainScreenShowsAllFiveTabsWithOverviewSelectedAndHistoryClickSwitches() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val views = all(activity.findViewById(android.R.id.content))
                labels.forEach { assertNotNull("Tab $it fehlt", views.singleOrNull { v -> v.tag == "navigation_item_$it" }) }
                assertTrue(views.single { it.tag == "navigation_item_Übersicht" }.isSelected)
                views.single { it.tag == "navigation_item_Verlauf" }.performClick()
            }
            scenario.onActivity { activity ->
                val views = all(activity.findViewById(android.R.id.content))
                assertTrue(views.single { it.tag == "navigation_item_Verlauf" }.isSelected)
                assertFalse(views.single { it.tag == "navigation_item_Übersicht" }.isSelected)
                views.single { it.tag == "navigation_item_Aktivitäten" }.performClick()
            }
            scenario.onActivity { activity ->
                val views = all(activity.findViewById(android.R.id.content))
                assertTrue(views.single { it.tag == "navigation_item_Aktivitäten" }.isSelected)
                assertTrue(views.single { it.tag == "activities_view" }.isShown)
                assertFalse(views.single { it.tag == "analysen_view" }.isShown)
                views.single { it.tag == "navigation_item_Gerät" }.performClick()
            }
            scenario.onActivity { activity ->
                val views = all(activity.findViewById(android.R.id.content))
                assertTrue(views.single { it.tag == "navigation_item_Gerät" }.isSelected)
                assertTrue(views.single { it.tag == "device_group_band" }.isShown)
                assertFalse(views.single { it.tag == "activities_view" }.isShown)
                views.single { it.tag == "navigation_item_Verlauf" }.performClick()
            }
            scenario.onActivity { activity ->
                val views = all(activity.findViewById(android.R.id.content))
                assertTrue(views.single { it.tag == "navigation_item_Verlauf" }.isSelected)
                assertFalse(views.single { it.tag == "device_group_band" }.isShown)
            }
        }
    }
}

package de.pulselibre

import android.view.View
import android.view.ViewGroup
import android.view.View.MeasureSpec
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/** Body profile card: derived age, BMI with written category, quick weight dialog (#117, #118). Emulator only. */
@RunWith(AndroidJUnit4::class)
class BodyProfileCardTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val prefs get() = instrumentation.targetContext.getSharedPreferences("local_personal_profile", 0)

    private fun all(view: View, out: MutableList<View> = mutableListOf()): List<View> {
        out += view
        if (view is ViewGroup) for (i in 0 until view.childCount) all(view.getChildAt(i), out)
        return out
    }

    private fun texts(activity: MainActivity) =
        all(activity.findViewById(android.R.id.content)).filterIsInstance<TextView>().map { it.text.toString() }

    private fun find(text: String, timeoutMs: Long = 15000): AccessibilityNodeInfo? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)?.firstOrNull()?.let { return it }
            Thread.sleep(100)
        }
        return null
    }

    private fun click(node: AccessibilityNodeInfo) {
        var n: AccessibilityNodeInfo? = node
        while (n != null && !n.isClickable) n = n.parent
        n!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun withProfile(block: () -> Unit) {
        val saved = prefs.all.toMap()
        try { block() } finally {
            prefs.edit().clear().apply { saved.forEach { (k, v) -> if (v is String) putString(k, v) } }.commit()
        }
    }

    @Test fun bodyBatteryReadoutShowsOnlyValidMeasurements() {
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val view = BodyProfileBatteryView(context, 68, android.graphics.Color.WHITE, android.graphics.Color.WHITE)
            val label = view.findViewWithTag<TextView>("body_battery_percent")
            val badge = view.findViewWithTag<View>("body_battery_overlay")
            val icon = view.findViewWithTag<View>("body_battery_icon")
            val format = java.text.NumberFormat.getPercentInstance(context.resources.configuration.locales[0])
            val size = (68 * context.resources.displayMetrics.density + 0.5f).toInt()
            view.measure(MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY))
            view.layout(0, 0, size, size)
            assertEquals("–", label.text.toString())
            assertNotNull("Body Battery overlay is inside the avatar", badge)
            assertNotNull("existing Body Battery icon is reused", icon)
            assertTrue("overlay fits inside the avatar width", badge.left >= 0 && badge.right <= size)
            assertTrue("overlay stays inside avatar and below the outer ring", badge.bottom <= size - (7 * context.resources.displayMetrics.density).toInt())
            assertNull("stress is no longer squeezed into the avatar column", view.findViewWithTag<View>("stress_level"))
            for (level in listOf(0, 43, 100)) {
                view.setBodyBattery(level)
                assertEquals(format.format(level / 100.0), label.text.toString())
                assertTrue(label.contentDescription.toString().contains(format.format(level / 100.0)))
            }
            view.setBodyBattery(101)
            assertEquals("–", label.text.toString())
            view.setBodyBattery(42)
            view.setBodyBattery(null)
            assertEquals("–", label.text.toString())
        }
    }

    @Test fun stressBarUsesOnlyRealValuesAndFitsNarrowLayouts() {
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            for (fontScale in listOf(1.0f, 1.3f, 1.5f)) {
                val config = android.content.res.Configuration(base.resources.configuration).apply { this.fontScale = fontScale }
                val context = base.createConfigurationContext(config)
                val row = StressLevelBarView(context, android.graphics.Color.WHITE, android.graphics.Color.LTGRAY, android.graphics.Color.WHITE)
                val value = row.findViewWithTag<TextView>("stress_level")
                val bar = row.findViewWithTag<View>("stress_level_bar")
                for (screenWidthDp in listOf(320, 360, 412)) {
                    // The profile card itself has 14 dp + 16 dp horizontal padding.
                    val width = ((screenWidthDp - 30) * context.resources.displayMetrics.density + 0.5f).toInt()
                    row.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(240, MeasureSpec.AT_MOST))
                    row.layout(0, 0, width, row.measuredHeight)
                    assertTrue("stress track remains visible at $screenWidthDp dp / fontScale $fontScale", bar.measuredWidth > 0)
                    assertTrue("stress text stays inside the card", value.right <= width)
                    assertTrue("stress bar stays inside the card", bar.right <= width)
                }
                // #1022: value and status word share the heading; ranges 0–25, 26–50, 51–75, 76–100
                for ((level, range) in listOf(0 to R.string.stress_range_rest, 25 to R.string.stress_range_rest,
                        26 to R.string.stress_range_low, 50 to R.string.stress_range_low, 51 to R.string.stress_range_medium,
                        75 to R.string.stress_range_medium, 76 to R.string.stress_range_high, 85 to R.string.stress_range_high,
                        100 to R.string.stress_range_high)) {
                    row.setStress(level)
                    assertEquals(context.getString(R.string.main_stress_value_status, level, context.getString(range)), value.text.toString())
                    assertTrue(row.contentDescription.contains(level.toString()))
                    assertTrue(row.contentDescription.contains(context.getString(range)))
                }
                for (missing in listOf<Int?>(null, -1, 101)) {
                    row.setStress(missing)
                    assertEquals("–", value.text.toString())
                    assertTrue(row.contentDescription.contains("100"))
                }
            }
        }
    }

    @Test fun stressBarIsBelowTheEntireBodyProfileRow() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                val bodyRow = all(root).single { it.tag == "body_profile_values_row" }
                val stressRow = all(root).single { it.tag == "stress_level_row" }
                assertSame("stress bar and all profile values share the profile card", bodyRow.parent, stressRow.parent)
                val parent = bodyRow.parent as ViewGroup
                assertTrue("stress row follows the complete avatar + profile-values row", parent.indexOfChild(stressRow) > parent.indexOfChild(bodyRow))
            }
        }
    }

    @Test fun showsDerivedAgeAndBmiWithCategoryText() = withProfile {
        val birth = LocalDate.now().minusYears(40).minusDays(1)
        prefs.edit().putString("height_cm", "180").putString("weight_kg", "80").putString("birth_date", birth.toString())
            .putString("age_years", "99").commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val t = texts(activity)
                assertTrue("Alter abgeleitet", t.any { it == "40 Jahre" })
                assertFalse("gespeichertes Alter wird ignoriert", t.any { it == "99 Jahre" })
                assertTrue("BMI 24,7", t.any { it.startsWith("24,7") })
                assertTrue("Kategorie als Text", t.any { it.contains("Normalgewicht") })
            }
        }
    }

    @Test fun legacyAgeWithoutBirthDateIsKeptAndUnder20GetsNoRating() = withProfile {
        prefs.edit().putString("height_cm", "170").putString("weight_kg", "60").remove("birth_date").putString("age_years", "17").commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val t = texts(activity)
                assertTrue(t.any { it == "17 Jahre" })
                assertTrue(t.any { it.contains("keine BMI-Bewertung") })
                assertFalse(t.any { it.contains("Normalgewicht") })
            }
        }
    }

    @Test fun quickWeightCancelKeepsValueAndStepsChangeOnlyTheEditor() = withProfile {
        prefs.edit().putString("height_cm", "180").putString("weight_kg", "80").commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val row = all(activity.findViewById(android.R.id.content)).single { it.tag == "body_weight_row" }
                assertTrue(row.isClickable); assertTrue(row.contentDescription.contains("Tippen zum Ändern"))
                assertTrue("kein Waagen-Button mehr unter der Karte", all(activity.findViewById(android.R.id.content)).none { it.tag == "body_scale_button" })
                row.performClick()
            }
            val dialog = DialogTestSupport.awaitDialog("Gewicht (kg)")
            // + raises the editor by 0.1 kg but stores nothing
            var shown = ""
            instrumentation.runOnMainSync {
                val plus = all(dialog.window!!.decorView).first { it.tag == "weight_plus" }
                plus.performClick()
                shown = all(dialog.window!!.decorView).filterIsInstance<android.widget.EditText>().first().text.toString()
            }
            assertEquals("80,1", shown)
            DialogTestSupport.clickButton(dialog, androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
            Thread.sleep(300)
            assertEquals("80", prefs.getString("weight_kg", null))
        }
    }

    /** Regression: saving via the header settings button must refresh the profile card (height/weight stayed "–"). */
    @Test fun savingViaHeaderSettingsButtonRefreshesProfileCard() {
        prefs.edit().remove("height_cm").remove("weight_kg").commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                // values appear in the dialog fields only; the card still shows "–" until saved via the header button
                prefs.edit().putString("height_cm", "196").putString("weight_kg", "99.2").commit()
                val button = all(activity.findViewById(android.R.id.content))
                    .first { it.contentDescription?.toString()?.startsWith("Einstellungen öffnen") == true }
                button.performClick()
            }
            val settings = DialogTestSupport.awaitDialog("Speichern")
            DialogTestSupport.clickText(settings, "Speichern")
            val end = System.currentTimeMillis() + 10000
            var ok = false
            while (System.currentTimeMillis() < end && !ok) {
                scenario.onActivity { ok = texts(it).contains("196 cm") && texts(it).contains("99.2 kg") }
                Thread.sleep(200)
            }
            assertTrue("Profilkarte zeigt Größe/Gewicht nach Speichern nicht", ok)
        }
        prefs.edit().remove("height_cm").remove("weight_kg").commit()
    }
}

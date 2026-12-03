package de.pulselibre.ui.main

import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.DialogProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QuickWeightDialogBuilderTest {
    @Test fun stepsAndSavesTheValueOnlyWhenConfirmed() {
        ActivityScenario.launch(de.pulselibre.MainActivity::class.java).use { scenario ->
            val savedValues = mutableListOf<Double>()
            lateinit var dialog: androidx.appcompat.app.AlertDialog
            scenario.onActivity { activity ->
                QuickWeightDialogBuilder(activity, "80", onSave = { savedValues.add(it) }).show()
                dialog = requireNotNull(DialogProbe.current)
                val input = dialog.window?.decorView?.findViewWithTag<EditText>("weight_input")
                assertNotNull(input)
                assertEquals("80", input!!.text.toString())
                val plus = dialog.window?.decorView?.findViewWithTag<TextView>("weight_plus")
                assertNotNull(plus)
                plus!!.performClick()
                assertEquals("80,1", input.text.toString())
                input.setText("81")
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
            }
            scenario.onActivity {
                assertEquals(listOf(81.0), savedValues)
                assertTrue(!dialog.isShowing)
            }
        }
    }
    @Test fun keepsAnOutOfRangeValueOpenWithoutSaving() {
        ActivityScenario.launch(de.pulselibre.MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var saved = false
                QuickWeightDialogBuilder(activity, "80", onSave = { saved = true }).show()
                val dialog = requireNotNull(DialogProbe.current)
                dialog.window?.decorView?.findViewWithTag<EditText>("weight_input")?.setText("401")
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
                assertTrue(!saved)
                assertTrue(dialog.isShowing)
                dialog.cancel()
            }
        }
    }

}

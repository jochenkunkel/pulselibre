package de.pulselibre

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** #204 phase B: hint is hidden without data, shows the headline with data and opens a read-only list. */
@RunWith(AndroidJUnit4::class)
class UnknownFieldsViewTest {
    private val context = AppLanguageSettings.wrap(ApplicationProvider.getApplicationContext<Context>())
    private fun all(v: View): List<View> =
        listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } } ?: emptyList())

    private fun field(number: Int) = StoredFitUnmappedField(
        "c".repeat(64), 20, StoredFitFieldKind.STANDARD, number, 134, 4, null, "FIELD_NOT_DECODED_BY_APP", 1, 7, null, null, "d", "p",
        FitFieldInventoryStatus.UNREVIEWED
    )

    @Test fun hiddenWhenNothingIsStoredAndOpensListWhenFieldsExist() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var view: UnknownFieldsView? = null
            scenario.onActivity { activity ->
                val v = UnknownFieldsView(activity).apply { tabShown = true }
                (activity.findViewById<ViewGroup>(android.R.id.content)).addView(v)
                v.show(UnknownFieldsSummary.summarize(Strings.of(activity), emptyList()))
                assertEquals(View.GONE, v.visibility)
                v.show(UnknownFieldsSummary.summarize(Strings.of(activity), listOf(field(85), field(86))))
                assertEquals(View.VISIBLE, v.visibility)
                // Another tab is open: content alone must not show the card there (S10, 26.11.2026).
                v.tabShown = false
                assertEquals(View.GONE, v.visibility)
                v.tabShown = true
                assertEquals(View.VISIBLE, v.visibility)
                val texts = all(v).filterIsInstance<TextView>().map { it.text.toString() }
                assertTrue(texts.contains("Unbekannte FIT-Feldtypen: Bedeutung noch nicht zugeordnet (2 Typen)"))
                assertTrue(v.contentDescription.toString().contains("Tippen für Details"))
                view = v
                v.performClick()
            }
            val dialog = DialogTestSupport.awaitDialog("Unbekannte FIT-Feldtypen: Bedeutung noch nicht zugeordnet (2 Typen)")
            // grouped by message number, collapsed until tapped (#204 follow-up)
            assertTrue(DialogTestSupport.containsText(dialog, "FIT-Nachricht 20 · 2 Feldtypen · 14 Meldungen"))
            assertFalse(DialogTestSupport.containsText(dialog, "FIT-Nachricht 20 · Feld 85"))
            DialogTestSupport.clickText(dialog, "FIT-Nachricht 20 · 2 Feldtypen")
            assertTrue(DialogTestSupport.containsText(dialog, "FIT-Nachricht 20 · Feld 85"))
            assertTrue(DialogTestSupport.containsText(dialog, "7 Meldungen in 1 Datei"))
            assertTrue(DialogTestSupport.containsText(dialog, "ungeprüft"))
        }
    }

    @Test fun entryOffersAStatusChoiceThatStatesNoMeasurementDataIsChanged() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val v = UnknownFieldsView(activity).apply { tabShown = true }
                (activity.findViewById<ViewGroup>(android.R.id.content)).addView(v)
                v.show(UnknownFieldsSummary.summarize(Strings.of(activity), listOf(field(85))))
                v.performClick()
            }
            val dialog = DialogTestSupport.awaitDialog("Unbekannter FIT-Feldtyp: Bedeutung noch nicht zugeordnet (1 Typ)")
            DialogTestSupport.clickText(dialog, "FIT-Nachricht 20 · 1 Feldtyp")
            DialogTestSupport.clickText(dialog, "Status ändern")
            val choice = DialogTestSupport.awaitDialog("Status: FIT-Nachricht 20 · Feld 85")
            assertTrue(DialogTestSupport.containsText(choice, "Es werden keine Messdaten verändert"))
            // die Listeneinträge werden erst nach dem ersten Layout-Durchlauf angelegt
            val end = System.currentTimeMillis() + 5000
            val options = listOf("ungeprüft", "in Prüfung", "unterstützt", "ignoriert")
            while (System.currentTimeMillis() < end && !options.all { DialogTestSupport.containsText(choice, it) }) Thread.sleep(100)
            options.forEach { assertTrue(it, DialogTestSupport.containsText(choice, it)) }
        }
    }

    @Test fun bytePreviewNeedsAWarnedConfirmationAndFailsClosedForMissingOriginals() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val v = UnknownFieldsView(activity).apply { tabShown = true }
                (activity.findViewById<ViewGroup>(android.R.id.content)).addView(v)
                v.show(UnknownFieldsSummary.summarize(Strings.of(activity), listOf(field(85))))
                v.performClick()
            }
            val list = DialogTestSupport.awaitDialog("Unbekannter FIT-Feldtyp: Bedeutung noch nicht zugeordnet (1 Typ)")
            DialogTestSupport.clickText(list, "FIT-Nachricht 20 · 1 Feldtyp")
            // nothing raw is shown before the explicit action
            assertFalse(DialogTestSupport.containsText(list, "Vorkommen"))
            DialogTestSupport.clickText(list, "Beispielbytes ansehen")
            val warning = DialogTestSupport.awaitDialog("Beispielbytes ansehen?")
            assertTrue(DialogTestSupport.containsText(warning, "sensible Gesundheits- und Geräteinformationen"))
            DialogTestSupport.clickButton(warning, android.content.DialogInterface.BUTTON_POSITIVE)
            // the synthetic source hash has no stored original: the preview must say so instead of inventing bytes
            val preview = DialogTestSupport.awaitDialog("FIT-Nachricht 20 · Feld 85")
            assertTrue(DialogTestSupport.containsText(preview, "Datei 1: Original nicht lesbar oder nicht gültig."))
        }
    }
}

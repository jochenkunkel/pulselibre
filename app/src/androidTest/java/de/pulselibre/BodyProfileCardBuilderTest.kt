package de.pulselibre

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ui.main.BodyProfileCardBuilder
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BodyProfileCardBuilderTest {
    @Test fun buildsProfileRowsAndRoutesSettingsActionToTheHost() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settingsOpened = AtomicBoolean(false)
        val rowExists = AtomicBoolean(false)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val card = BodyProfileCardBuilder(
                context = context,
                palette = AppPalette.of(context),
                onShowDataInfo = {},
                onOpenSettings = { refresh ->
                    settingsOpened.set(true)
                    refresh()
                },
                showQuickWeight = { onSaved -> onSaved() },
                showBmiInfo = {},

                showEnergyInfo = { _ -> },
            ).build()
            rowExists.set(card.view.findViewWithTag<View>("body_weight_row") != null)
            card.view.performClick()
        }
        assertTrue("Gewichtszeile bleibt im Profil sichtbar", rowExists.get())
        assertTrue("Einstellungsaktion wird an die Activity weitergereicht", settingsOpened.get())
    }

    @Test fun narrowProfileUsesStackedRowsAndOmitsTheHeaderIcon() {
        val baseContext = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(baseContext.resources.configuration).apply { screenWidthDp = 320 }
        val context = baseContext.createConfigurationContext(configuration)
        val rowOrientation = AtomicBoolean(false)
        val headerChildCount = java.util.concurrent.atomic.AtomicInteger()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val card = BodyProfileCardBuilder(
                context = context,
                palette = AppPalette.of(context),
                onShowDataInfo = {},
                onOpenSettings = {},
                showQuickWeight = {},
                showBmiInfo = {},

                showEnergyInfo = { _ -> },
            ).build()
            val valuesRow = card.view.findViewWithTag<View>("body_profile_values_row") as LinearLayout
            rowOrientation.set(valuesRow.orientation == LinearLayout.VERTICAL)
            headerChildCount.set((card.view.getChildAt(0) as ViewGroup).childCount)
        }
        assertTrue("Schmales Profil muss Werte vertikal anordnen", rowOrientation.get())
        assertEquals("Schmales Profil lässt das Piktogramm aus", 2, headerChildCount.get())
    }
}

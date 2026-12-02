package de.pulselibre

import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ui.main.BodyProfileCardBuilder
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertTrue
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
            ).build()
            rowExists.set(card.view.findViewWithTag<View>("body_weight_row") != null)
            card.view.performClick()
        }
        assertTrue("Gewichtszeile bleibt im Profil sichtbar", rowExists.get())
        assertTrue("Einstellungsaktion wird an die Activity weitergereicht", settingsOpened.get())
    }
}

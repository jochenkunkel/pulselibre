package de.pulselibre.ui.main

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppPalette
import de.pulselibre.R
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BandActivityControlsViewTest {
    @Test fun rendersActivityStateAndDelegatesEndAction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val palette = AppPalette.of(context)
        val density = context.resources.displayMetrics.density
        val clicked = AtomicBoolean(false)

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val controls = BandActivityControlsView(
                context = context,
                palette = palette,
                mutedColor = palette.muted,
                dp = { value -> (value * density + 0.5f).toInt() },
                onEndRequested = { clicked.set(true) },
            )

            assertEquals(context.getString(R.string.band_activity_running), controls.activityStatus.text.toString())
            assertEquals("band_activity_state", controls.activityStatus.tag)
            assertEquals(View.GONE, controls.activityStatus.visibility)

            controls.render(
                activityRunning = true,
                endInProgress = false,
                manualSync = false,
                automaticSync = false,
            )
            assertEquals(View.VISIBLE, controls.activityStatus.visibility)
            assertTrue(controls.endAction.isEnabled)
            assertEquals(1f, controls.endAction.alpha, 0f)
            assertEquals(Color.WHITE, controls.endAction.currentTextColor)
            assertEquals(palette.primary, (controls.endAction.background as GradientDrawable).color?.defaultColor)
            controls.endAction.performClick()

            controls.render(
                activityRunning = true,
                endInProgress = false,
                manualSync = true,
                automaticSync = false,
            )
            assertFalse(controls.endAction.isEnabled)
            assertEquals(0.48f, controls.endAction.alpha, 0f)
            assertEquals(palette.muted, controls.endAction.currentTextColor)
            assertEquals(palette.card, (controls.endAction.background as GradientDrawable).color?.defaultColor)

            controls.render(
                activityRunning = false,
                endInProgress = false,
                manualSync = false,
                automaticSync = false,
            )
            assertEquals(View.GONE, controls.activityStatus.visibility)
            assertFalse(controls.endAction.isEnabled)
            assertEquals(View.GONE, controls.endAction.visibility)
        }

        assertTrue(clicked.get())
    }
}

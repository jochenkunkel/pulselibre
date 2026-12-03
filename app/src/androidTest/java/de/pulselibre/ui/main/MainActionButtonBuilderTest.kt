package de.pulselibre.ui.main

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppPalette
import de.pulselibre.PlIcon
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActionButtonBuilderTest {
    @Test fun buildsPrimaryAndSecondaryButtonsAndDelegatesClicks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val palette = AppPalette.of(context)
        val primaryClicked = AtomicBoolean(false)
        val secondaryClicked = AtomicBoolean(false)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val density = context.resources.displayMetrics.density
            val builder = MainActionButtonBuilder(context, palette) { value -> (value * density + 0.5f).toInt() }
            val primary = builder.build("History", icon = PlIcon.HISTORY) { primaryClicked.set(true) }
            val secondary = builder.build("Locked", primary = false) { secondaryClicked.set(true) }

            assertEquals("History", primary.text.toString())
            assertEquals(PlIcon.HISTORY.label, primary.contentDescription.toString())
            assertNotNull(primary.compoundDrawablesRelative[0])
            assertEquals(52, (primary.minHeight / density + 0.5f).toInt())
            assertEquals(palette.primary, (primary.background as android.graphics.drawable.GradientDrawable).color?.defaultColor)
            assertTrue(primary.isClickable && primary.isFocusable)

            assertEquals("Locked", secondary.text.toString())
            assertNull(secondary.contentDescription)
            assertNull(secondary.compoundDrawablesRelative[0])
            assertEquals(palette.accent, secondary.currentTextColor)
            assertEquals(palette.tinted, (secondary.background as android.graphics.drawable.GradientDrawable).color?.defaultColor)
            assertTrue(secondary.isClickable && secondary.isFocusable)

            primary.performClick()
            secondary.performClick()
        }
        assertTrue(primaryClicked.get())
        assertTrue(secondaryClicked.get())
    }
}

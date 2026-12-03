package de.pulselibre.ui.main

import android.graphics.Typeface
import android.util.TypedValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainScreenViewFactoryTest {
    @Test fun textAndRoundedBackgroundKeepThemeStyleAndDimensionRules() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val palette = AppPalette.of(context)
        val density = context.resources.displayMetrics.density
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val views = MainScreenViewFactory(context, palette) { value -> (value * density + 0.5f).toInt() }
            val regular = views.text("Status", 14f, palette.muted)
            val heading = views.text("Title", 18f, bold = true)
            val rounded = views.rounded(palette.card, 14)

            assertEquals("Status", regular.text.toString())
            assertEquals(
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, context.resources.displayMetrics),
                regular.textSize,
                0.1f,
            )
            assertEquals(palette.muted, regular.currentTextColor)
            assertFalse(regular.includeFontPadding)
            assertEquals(Typeface.BOLD, heading.typeface.style)
            assertEquals(palette.ink, heading.currentTextColor)
            assertEquals(palette.card, rounded.color?.defaultColor)
            assertEquals((14 * density + 0.5f).toInt().toFloat(), rounded.cornerRadius)
        }
    }
}

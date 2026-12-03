package de.pulselibre.ui.device

import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceScanRowBuilderTest {
    @Test fun preservesDescriptionAccessibilityAndCardStyle() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val palette = AppPalette.of(context)
        val density = context.resources.displayMetrics.density
        lateinit var row: android.widget.TextView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            row = DeviceScanRowBuilder(context, palette) { value -> (value * density + 0.5f).toInt() }
                .build("CIRQA advertisement details")
        }

        assertEquals("CIRQA advertisement details", row.text.toString())
        assertEquals(row.text.toString(), row.contentDescription.toString())
        assertEquals(
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, context.resources.displayMetrics),
            row.textSize,
            0.01f,
        )
        assertEquals(palette.ink, row.currentTextColor)
        assertEquals((16 * density + 0.5f).toInt(), row.paddingLeft)
        assertFalse(row.isClickable)
        val background = row.background as? GradientDrawable
        assertNotNull(background)
        assertEquals(16 * density, background!!.cornerRadius, 0.01f)
        assertEquals(palette.card, background.color?.defaultColor)
    }
}

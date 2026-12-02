package de.pulselibre.ui.main

import android.view.View
import android.widget.LinearLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppPalette
import de.pulselibre.HeaderBrandView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainHeaderScaffoldBuilderTest {
    @Test fun buildsTheFixedBrandScaffoldAndDelegatesRunningActivityClick() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val density = context.resources.displayMetrics.density
            val dp: (Int) -> Int = { value -> (value * density + 0.5f).toInt() }
            var openedActivity = false
            val scaffold = MainHeaderScaffoldBuilder(context, AppPalette.of(context), dp)
                .build { openedActivity = true }

            assertEquals(LinearLayout.VERTICAL, scaffold.backdrop.orientation)
            assertEquals(dp(136), scaffold.backdrop.minimumHeight)
            assertEquals(dp(14), scaffold.backdrop.paddingLeft)
            assertEquals(1, scaffold.backdrop.childCount)
            assertEquals(dp(52), scaffold.backdrop.getChildAt(0).layoutParams.height)
            assertEquals(LinearLayout.HORIZONTAL, scaffold.brandRow.orientation)
            assertNull(scaffold.brandRow.parent)
            assertFalse(scaffold.logo.isClickable)
            assertFalse(scaffold.logo.isFocusable)
            val brand = scaffold.brandRow.getChildAt(0) as HeaderBrandView
            assertEquals(3, brand.childCount)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, scaffold.logo.importantForAccessibility)

            scaffold.logo.activityRunning = true
            scaffold.logo.isClickable = true
            scaffold.logo.performClick()
            assertTrue(openedActivity)
        }
    }
}

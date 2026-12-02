package de.pulselibre.ui.main

import android.text.TextUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppPalette
import de.pulselibre.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistorySyncStatusViewBuilderTest {
    @Test fun buildsPreviewAndKeepsClickAndAccessibilityActionsInSync() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val description = "diagnostic line\n".repeat(6).trim()
        lateinit var status: android.widget.TextView

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val density = context.resources.displayMetrics.density
            status = HistorySyncStatusViewBuilder(
                context = context,
                palette = AppPalette.of(context),
                initialText = description,
                dp = { value -> (value * density + 0.5f).toInt() },
            ).build()

            assertEquals(description, status.text.toString())
            assertEquals(description, status.contentDescription.toString())
            assertEquals(4, status.maxLines)
            assertEquals(TextUtils.TruncateAt.END, status.ellipsize)
            assertTrue(status.isClickable && status.isFocusable)

            val accessibilityInfo = status.createAccessibilityNodeInfo()
            assertTrue(accessibilityInfo.actionList.any { action ->
                action.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK &&
                    action.label?.toString() == context.getString(R.string.main_hist_status_toggle)
            })
            status.performClick()
            assertEquals(Int.MAX_VALUE, status.maxLines)
            assertEquals(null, status.ellipsize)

            status.performClick()
            assertEquals(4, status.maxLines)
            assertEquals(TextUtils.TruncateAt.END, status.ellipsize)
        }
    }
}

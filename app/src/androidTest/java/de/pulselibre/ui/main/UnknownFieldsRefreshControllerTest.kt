package de.pulselibre.ui.main

import android.view.View
import android.widget.LinearLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.Strings
import de.pulselibre.UnknownFieldsSummary
import de.pulselibre.UnknownFieldsView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UnknownFieldsRefreshControllerTest {
    @Test fun refreshShowsSummaryAndUpdatesSpacingButSkipsDestroyedActivity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val strings = Strings.of(context)
        val empty = UnknownFieldsSummary.summarize(strings, emptyList())
        val nonEmpty = empty.copy(typeCount = 1, headline = "Unknown field", explanation = "Review available")
        var currentSummary = nonEmpty
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val activeView = UnknownFieldsView(context).apply { tabShown = true }
            activeView.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 24 }
            val active = UnknownFieldsRefreshController(
                context = context,
                view = activeView,
                dp = { it },
                isDestroyed = { false },
                executeInBackground = { action -> action() },
                dispatchToMain = { action -> action() },
                summarize = { currentSummary },
            )

            active.refresh()
            assertEquals(View.VISIBLE, activeView.visibility)
            assertEquals(8, (activeView.layoutParams as LinearLayout.LayoutParams).bottomMargin)

            currentSummary = empty
            active.refresh()
            assertEquals(View.GONE, activeView.visibility)
            assertEquals(0, (activeView.layoutParams as LinearLayout.LayoutParams).bottomMargin)

            val destroyedView = UnknownFieldsView(context).apply { tabShown = true }
            val destroyed = UnknownFieldsRefreshController(
                context = context,
                view = destroyedView,
                dp = { it },
                isDestroyed = { true },
                executeInBackground = { action -> action() },
                dispatchToMain = { action -> action() },
                summarize = { nonEmpty },
            )

            destroyed.refresh()
            assertEquals(View.GONE, destroyedView.visibility)
        }
    }
}

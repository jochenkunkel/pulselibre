package de.pulselibre.ui.main

import android.view.View
import android.widget.LinearLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.AppPalette
import de.pulselibre.R
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainDashboardTeaserBuilderTest {
    @Test fun buildsAccessibleTeasersAndRoutesEachClickToItsHostAction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val actions = AtomicInteger()
        lateinit var teasers: List<View>
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val density = context.resources.displayMetrics.density
            teasers = MainDashboardTeaserBuilder(
                context = context,
                palette = AppPalette.of(context),
                dp = { value -> (value * density + 0.5f).toInt() },
                onOpenAnalyses = { actions.addAndGet(1) },
                onOpenDayTimeline = { actions.addAndGet(10) },
            ).build()

            assertEquals(2, teasers.size)
            assertEquals("analysen_teaser", teasers[0].tag)
            assertEquals("day_timeline_teaser", teasers[1].tag)
            assertEquals(context.getString(R.string.main_trend_link_cd), teasers[0].contentDescription)
            assertEquals(context.getString(R.string.main_day_link_cd), teasers[1].contentDescription)
            assertTrue(teasers.all { it.isClickable && it.isFocusable })
            assertEquals(56, (teasers[0].minimumHeight / density + 0.5f).toInt())
            assertNotNull((teasers[0] as LinearLayout).getChildAt(1))

            teasers[0].performClick()
            teasers[1].performClick()
        }
        assertEquals(11, actions.get())
    }
}

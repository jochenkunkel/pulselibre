package de.pulselibre

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ui.main.MainTabContentBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainTabContentBuilderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun addsViewsToTheSharedRootAndKeepsPerTabInitialVisibility() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val density = context.resources.displayMetrics.density
            val root = LinearLayout(context)
            val builder = MainTabContentBuilder(root) { value -> (value * density + 0.5f).toInt() }
            val overview = View(context)
            val history = View(context)
            val analysis = View(context)
            val activity = View(context)

            builder.addOverview(overview, marginDp = 8)
            builder.addHistory(history, marginDp = 4)
            builder.addAnalysis(analysis, marginDp = 12)
            builder.addActivity(activity)

            assertEquals(4, root.childCount)
            assertSame(root, overview.parent)
            assertSame(root, history.parent)
            assertSame(root, analysis.parent)
            assertSame(root, activity.parent)
            assertEquals(View.VISIBLE, overview.visibility)
            assertEquals(View.GONE, history.visibility)
            assertEquals(View.GONE, analysis.visibility)
            assertEquals(View.GONE, activity.visibility)
            assertEquals(1, builder.overviewViews.size)
            assertSame(overview, builder.overviewViews.single())
            assertSame(history, builder.historyViews.single())
            assertSame(analysis, builder.analysisViews.single())
            assertSame(activity, builder.activityViews.single())
            assertEquals((8 * density + 0.5f).toInt(), (overview.layoutParams as LinearLayout.LayoutParams).bottomMargin)
        }
    }
}

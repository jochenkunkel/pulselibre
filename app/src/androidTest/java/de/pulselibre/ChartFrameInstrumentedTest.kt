package de.pulselibre

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChartFrameInstrumentedTest {
    @Test fun longMarkerAndNarrowPlotRenderInBothThemes() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val base = ApplicationProvider.getApplicationContext<Context>()
            for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
                val config = Configuration(base.resources.configuration).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                }
                val context = base.createConfigurationContext(config)
                val density = context.resources.displayMetrics.density
                val w = (100 * density).toInt()
                val h = (160 * density).toInt()
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                val frame = ChartFrame(context)
                val plot = frame.plot(w, h)
                frame.horizontal(canvas, plot, listOf(0.0, 1.0), { if (it == 0.0) plot.bottom else plot.top }, frame::number)
                frame.xAxis(canvas, plot, listOf(plot.left to "00:00", plot.right to "24:00"))
                frame.marker(canvas, plot, plot.right, plot.centerY(), "24:00 · 123456789.123456789 bpm", AppPalette.of(context).pulse)
                frame.markerLabel(canvas, plot, plot.left, context.getString(R.string.tl_no_data))
                bitmap.recycle()
            }
        }
    }
}

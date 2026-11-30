package de.pulselibre

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Header mark: light theme gets a thin light edge (contrast against the violet banner), dark theme stays plain. */
@RunWith(AndroidJUnit4::class)
class PulseLogoViewTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun render(outline: Boolean, active: Boolean = false): Bitmap {
        val view = PulseLogoView(context, outline).apply { activityRunning = active }
        val size = (48 * context.resources.displayMetrics.density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, size, size)
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
    }

    /** Brightness of the pixel at the middle of the left edge, 1 dp inside (where the outline is drawn). */
    private fun edgeBrightness(bitmap: Bitmap): Int {
        val x = (context.resources.displayMetrics.density * 0.9f).toInt().coerceAtLeast(1)
        val c = bitmap.getPixel(x, bitmap.height / 2)
        return (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
    }

    @Test fun outlineMakesTheEdgeClearlyLighterThanTheVioletFill() {
        val plain = edgeBrightness(render(false))
        val outlined = edgeBrightness(render(true))
        assertTrue("plain=$plain outlined=$outlined", plain < 130)         // violet fill #5127C9: channel mean = 107
        assertTrue("plain=$plain outlined=$outlined", outlined > plain + 70) // visibly lighter edge
    }

    /** #801: an activity changes only the pulse line inside the heart (icon coordinates x 265..400, y 286..353). */
    @Test fun activityTintsOnlyThePulseLine() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val still = render(false); val active = render(false, active = true)
            val s = still.width / 512f
            var inside = 0; var outside = 0
            for (y in 0 until still.height) for (x in 0 until still.width) {
                if (still.getPixel(x, y) == active.getPixel(x, y)) continue
                val ix = x / s; val iy = y / s
                if (ix in 262f..402f && iy in 282f..356f) inside++ else outside++
            }
            assertTrue("pulse line changed: $inside", inside > 0)
            assertTrue("nothing else may change: $outside", outside == 0)
        }
    }
}

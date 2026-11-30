package de.pulselibre

import android.content.Context
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FoldTilesTest {
    @Test fun customHeaderAndLazyBodyRetainFoldState() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val prefs = context.getSharedPreferences("fold_tiles_instrumentation", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            val title = SpannableString("Activity +14 m").apply {
                setSpan(RelativeSizeSpan(.85f), 9, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val actions = TextView(context).apply { text = "Share" }
            val tile = FoldTiles.create(context, "entry", title, false, FoldTiles.Level.SUB, "entry", prefs,
                headerLayout = { header -> LinearLayout(context).apply { addView(header); addView(actions) } }) { body, open ->
                if (open) body.addView(TextView(context)) else body.removeAllViews()
            }
            assertFalse(tile.isOpen)
            assertEquals(View.VISIBLE, actions.visibility)
            assertEquals(1, (tile.header.text as Spanned).getSpans(0, tile.header.text.length, RelativeSizeSpan::class.java).size)
            tile.header.performClick()
            assertTrue(tile.isOpen)
            assertEquals(1, tile.body.childCount)
            assertTrue(prefs.getBoolean("entry", false))
            tile.header.performClick()
            assertFalse(tile.isOpen)
            assertEquals(0, tile.body.childCount)
            assertEquals(View.VISIBLE, actions.visibility)
            assertFalse(FoldTiles.create(context, "entry", title, true, FoldTiles.Level.SUB, "entry", prefs).isOpen)
            prefs.edit().clear().commit()
        }
    }
}

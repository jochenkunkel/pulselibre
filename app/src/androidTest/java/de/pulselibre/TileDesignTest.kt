package de.pulselibre

import android.content.Context
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TileDesignTest {
    @Test fun foldLevelsUseSharedTypographyAndPreserveState() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val prefs = context.getSharedPreferences("tile_design_test", Context.MODE_PRIVATE)
            for (level in FoldTiles.Level.entries) {
                val key = "level_${level.name}"
                prefs.edit().remove(key).commit()
                val tile = FoldTiles.create(context, key, "Title", false, level, key, prefs)
                val expected = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, level.textSp, context.resources.displayMetrics)
                assertEquals(expected, tile.header.textSize, 0.01f)
                assertEquals(android.graphics.Typeface.BOLD, tile.header.typeface.style)
                assertEquals(AppPalette.of(context).ink, tile.header.currentTextColor)
                assertEquals("+  Title", tile.header.text.toString())
                assertEquals(View.GONE, tile.body.visibility)
                assertTrue(tile.header.performClick())
                assertEquals("−  Title", tile.header.text.toString())
                assertEquals(View.VISIBLE, tile.body.visibility)
                assertTrue(prefs.getBoolean(key, false))
                prefs.edit().remove(key).commit()
            }
        }
    }
}

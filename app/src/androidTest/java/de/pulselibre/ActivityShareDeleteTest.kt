package de.pulselibre

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.activities.ActivityShareImage
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** #792: the share image renders offline; deleting a track removes its session and points. */
@RunWith(AndroidJUnit4::class)
class ActivityShareDeleteTest {
    @Test fun shareImageIsRenderedWithTrack() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val pts = (0 until 40).map { i -> PositionPoint(1_000L + i * 5_000, 48.1 + i * 0.0001, 11.5, 4f, "gps") }
            val content = ActivityShareImage.Content("Gehen", "Test", "So 29.11.2026 · 17:28", "1,20 km", null, "+14 m" to "−47 m",
                listOf(ActivityShareImage.Tile("Dauer", "3:15 min")), pts)
            val bmp = ActivityShareImage.render(context, content)
            assertEquals(1080, bmp.width); assertEquals(1350, bmp.height)
            val map = ActivityShareImage.mapSize(content)
            assertTrue("map present with a track", map != null && map.second >= 260)
            val colours = HashSet<Int>()
            for (y in 420 until 800 step 7) for (x in 60 until 1020 step 7) colours += bmp.getPixel(x, y)
            assertTrue("track drawn", colours.size > 5)
        }
    }

    /** #811: indoor (no GPS), no name, a long title in two lines – no map, no profiles, nothing invented, no crash. */
    @Test fun indoorActivityWithLongTitleHasNoMap() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val content = ActivityShareImage.Content("Indoor-Radfahren auf dem Ergometer im Fitnessstudio am Sonntagnachmittag", null,
                "So 29.11.2026 · 17:28", null, "45:00 min", null, listOf(ActivityShareImage.Tile("Ø Puls", "121 bpm")), emptyList())
            assertEquals(null, ActivityShareImage.mapSize(content))
            val bmp = ActivityShareImage.render(context, content)
            assertEquals(1350, bmp.height)
        }
    }

    @Test fun deleteSessionRemovesPoints() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase(PositionTrackStore.NAME)
        PositionTrackStore(context).use { s ->
            val id = s.startSession(1L, null)
            s.add(id, PositionPoint(2_000L, 48.0, 11.0, 3f, "gps"))
            s.deleteSession(id)
            assertTrue(s.sessions().isEmpty())
            assertEquals(0, s.pointCount(id))
        }
    }
}

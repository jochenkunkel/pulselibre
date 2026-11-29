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
            val bmp = ActivityShareImage.render(context, ActivityShareImage.Content("Gehen", "Sonntag", listOf(ActivityShareImage.Tile("Dauer", "3:15 min")), pts))
            assertEquals(1080, bmp.width); assertEquals(1350, bmp.height)
            val colours = HashSet<Int>()
            for (y in 310 until 1000 step 7) for (x in 60 until 1020 step 7) colours += bmp.getPixel(x, y)
            assertTrue("track drawn", colours.size > 5)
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

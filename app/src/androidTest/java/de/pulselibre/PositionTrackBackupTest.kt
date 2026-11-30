package de.pulselibre

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.positiontracking.PositionPoint
import de.pulselibre.positiontracking.PositionTrackBackup
import de.pulselibre.positiontracking.PositionTrackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Backup v13 (#144/#792): position tracks survive export and restore unchanged. */
@RunWith(AndroidJUnit4::class)
class PositionTrackBackupTest {
    @Test fun tracksRoundTripThroughTheBackupLines() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase(PositionTrackStore.NAME)
        val id = PositionTrackStore(context).use { s ->
            val id = s.startSession(1_000L, null)
            s.add(id, PositionPoint(2_000L, 48.1, 11.5, 4f, "gps", 610.0, 1.2f, 90f))
            s.add(id, PositionPoint(7_000L, 48.1001, 11.5002, null, "network"))
            s.endSession(id, 7_000L); id
        }
        val lines = ArrayList<String>()
        PositionTrackBackup.export(context) { lines += it }
        assertEquals(3, lines.size)
        val parsed = PositionTrackBackup.validateAll(lines.asSequence())
        context.deleteDatabase(PositionTrackStore.NAME)
        PositionTrackBackup.restore(context, parsed)
        PositionTrackStore(context).use { s ->
            val session = s.sessions().single()
            assertEquals(id, session.id); assertEquals(7_000L, session.endMs)
            val pts = s.points(id)
            assertEquals(2, pts.size)
            assertEquals(4f, pts[0].accuracyMeters); assertEquals(null, pts[1].accuracyMeters)
        }
    }

    @Test fun pointWithoutSessionIsRejected() {
        val bad = """{"kind":"point","session":9,"t":1,"lat":48.0,"lon":11.0,"acc":null,"prov":null,"alt":null,"spd":null,"brg":null}"""
        assertTrue(runCatching { PositionTrackBackup.validateAll(sequenceOf(bad)) }.isFailure)
    }

    @Test fun unknownProviderIsDeduplicated() {
        // #803/6: two identical points without provider are stored once and read back with provider = null
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase(PositionTrackStore.NAME)
        PositionTrackStore(context).use { s ->
            val id = s.startSession(1L, null)
            assertTrue(s.add(id, PositionPoint(5_000L, 48.0, 11.0, 3f, null)))
            assertTrue(!s.add(id, PositionPoint(5_000L, 48.0, 11.0, 3f, null)))
            assertTrue(s.add(id, PositionPoint(5_000L, 48.0, 11.0, 3f, "gps")))
            val pts = s.points(id)
            assertEquals(2, pts.size)
            assertEquals(null, pts.first { it.provider == null }.provider)
        }
    }

    @Test fun staleActiveSessionIsClosedWhenNoServiceRuns() {
        // #803/2: an id left by a killed process does not count as a running track
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase(PositionTrackStore.NAME)
        val id = PositionTrackStore(context).use { it.startSession(1_000L, null) }
        context.getSharedPreferences("position_tracking", android.content.Context.MODE_PRIVATE).edit().putLong("active_session", id).commit()
        assertEquals(null, de.pulselibre.positiontracking.PositionTracking.liveSession(context))
        assertEquals(null, de.pulselibre.positiontracking.PositionTracking.activeSession(context))
        PositionTrackStore(context).use { assertEquals(1_000L, it.sessions().single().endMs) }
    }
}

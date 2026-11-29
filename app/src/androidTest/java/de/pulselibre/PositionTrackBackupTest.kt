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
}

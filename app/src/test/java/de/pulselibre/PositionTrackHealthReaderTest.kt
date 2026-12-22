package de.pulselibre

import android.test.mock.MockContext
import de.pulselibre.positiontracking.PositionSession
import de.pulselibre.positiontracking.PositionTrackHealthReadPort
import de.pulselibre.positiontracking.PositionTrackHealthReadRequest
import de.pulselibre.positiontracking.PositionTrackHealthReader
import de.pulselibre.positiontracking.PositionTrackHealthSample
import org.junit.Assert.assertEquals
import org.junit.Test

class PositionTrackHealthReaderTest {
    @Test fun requestsOnlyTheTrackWindowWithTheExistingSixtySecondPadding() {
        var observed: PositionTrackHealthReadRequest? = null
        val port = PositionTrackHealthReadPort { request ->
            observed = request
            listOf(PositionTrackHealthSample("heart_rate", 1_000L, 72.0))
        }
        val reader = PositionTrackHealthReader(MockContext(), port)

        val actual = reader.read(PositionSession(id = 7L, startMs = 60_000L, endMs = 180_000L, label = null))

        assertEquals(PositionTrackHealthReadRequest(0L, 240_000L), observed)
        assertEquals(mapOf("heartRateBpm" to listOf(1_000L to 72.0)), actual)
    }
}

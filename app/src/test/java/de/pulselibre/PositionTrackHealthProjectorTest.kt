package de.pulselibre

import de.pulselibre.positiontracking.PositionTrackHealthProjector
import de.pulselibre.positiontracking.PositionTrackHealthSample
import org.junit.Assert.assertEquals
import org.junit.Test

class PositionTrackHealthProjectorTest {
    @Test fun filtersDeduplicatesAndSortsHealthSamplesWithoutMixingMetrics() {
        val result = PositionTrackHealthProjector.project(
            listOf(
                PositionTrackHealthSample("bpm", 2_000L, 80.0),
                PositionTrackHealthSample("heart_rate", 1_000L, 70.0),
                PositionTrackHealthSample("bpm", 2_000L, 80.0),
                PositionTrackHealthSample("heart_rate", 3_000L, 0.0),
                PositionTrackHealthSample("spo2", 4_000L, 97.0),
                PositionTrackHealthSample("spo2_percent", 5_000L, 101.0),
                PositionTrackHealthSample("spo2_percent", 3_000L, 96.0),
                PositionTrackHealthSample("spo2", 3_000L, 96.0)
            )
        )

        assertEquals(listOf(1_000L to 70.0, 2_000L to 80.0), result.getValue("heartRateBpm"))
        assertEquals(listOf(3_000L to 96.0, 4_000L to 97.0), result.getValue("spo2Percent"))
    }

    @Test fun omitsMetricsWithoutValidSamples() {
        val result = PositionTrackHealthProjector.project(
            listOf(PositionTrackHealthSample("bpm", 1L, 241.0), PositionTrackHealthSample("spo2", 2L, 49.0))
        )

        assertEquals(emptyMap<String, List<Pair<Long, Double>>>(), result)
    }
}

package de.pulselibre

import de.pulselibre.positiontracking.PositionTrackHealthProjector
import org.junit.Assert.assertEquals
import org.junit.Test

class PositionTrackHealthProjectorTest {
    @Test fun filtersDeduplicatesAndSortsHealthSamplesWithoutMixingMetrics() {
        val result = PositionTrackHealthProjector.project(
            listOf(
                Triple("bpm", 2_000L, 80.0),
                Triple("heart_rate", 1_000L, 70.0),
                Triple("bpm", 2_000L, 80.0),
                Triple("heart_rate", 3_000L, 0.0),
                Triple("spo2", 4_000L, 97.0),
                Triple("spo2_percent", 5_000L, 101.0),
                Triple("spo2_percent", 3_000L, 96.0),
                Triple("spo2", 3_000L, 96.0)
            )
        )

        assertEquals(listOf(1_000L to 70.0, 2_000L to 80.0), result.getValue("heartRateBpm"))
        assertEquals(listOf(3_000L to 96.0, 4_000L to 97.0), result.getValue("spo2Percent"))
    }

    @Test fun omitsMetricsWithoutValidSamples() {
        val result = PositionTrackHealthProjector.project(
            listOf(Triple("bpm", 1L, 241.0), Triple("spo2", 2L, 49.0))
        )

        assertEquals(emptyMap<String, List<Pair<Long, Double>>>(), result)
    }
}

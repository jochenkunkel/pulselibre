package de.pulselibre.activities

import org.junit.Assert.assertEquals
import org.junit.Test

class BandLapsTest {
    @Test fun lapsGoToTheSessionThatContainsThem() {
        val a = BandSession(startMs = 0, durationSeconds = 600.0)
        val b = BandSession(startMs = 3_600_000, durationSeconds = 600.0)
        val laps = listOf(BandLap(300_000, mapOf("lap_distance" to 1_000.0)), BandLap(603_000, emptyMap()),
            BandLap(3_700_000, emptyMap()), BandLap(2_000_000, emptyMap()))
        val out = BandLaps.assign(listOf(a, b), laps)
        assertEquals(listOf(300_000L, 603_000L), out[0].laps.map { it.atMs }) // 3 s after the end still belongs
        assertEquals(listOf(3_700_000L), out[1].laps.map { it.atMs })
    }

    @Test fun lapRowLeavesMissingValuesOut() {
        val lap = BandLap(0, mapOf("lap_elapsed_time" to 305.4, "lap_distance" to 1_234.0,
            "lap_avg_heart_rate" to 141.0, "lap_max_heart_rate" to 158.0))
        assertEquals("2. · 5:05 · 1.23 km · Ø 141 / max 158 bpm", BandLapText.row(2, lap))
        assertEquals("1.", BandLapText.row(1, BandLap(0, mapOf("lap_distance" to 0.0))))
    }

    /** K7 regression: the lap line must read the keys the importer stores (metric name), not the profile field name. */
    @Test fun lapLineReadsTheStoredMetricKeys() {
        assertEquals("lap_elapsed_time", de.pulselibre.FitHistoricalObservations.Metric.LAP_ELAPSED_TIME.name.lowercase())
        assertEquals("lap_distance", de.pulselibre.FitHistoricalObservations.Metric.LAP_DISTANCE.name.lowercase())
    }

    @Test fun lapsWithDifferentDeviceOrFileProvenanceNeverAttachToAnotherSession() {
        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val a = BandSession(startMs = 0, durationSeconds = 600.0, sourceDeviceId = "band-a", sourceRecordId = "$shaA:18")
        val b = BandSession(startMs = 0, durationSeconds = 600.0, sourceDeviceId = "band-b", sourceRecordId = "$shaB:18")
        val c = BandSession(startMs = 0, durationSeconds = 600.0, sourceDeviceId = "band-a", sourceRecordId = "$shaB:19")
        val laps = listOf(
            BandLap(60_000, mapOf("lap_distance" to 1_000.0), deviceId = "band-a", sourceSha256 = shaA),
            BandLap(60_000, mapOf("lap_distance" to 2_000.0), deviceId = "band-b", sourceSha256 = shaB),
            BandLap(60_000, mapOf("lap_distance" to 3_000.0), deviceId = "band-a", sourceSha256 = shaB),
        )
        val out = BandLaps.assign(listOf(a, b, c), laps)
        assertEquals(listOf(1_000.0), out[0].laps.single().values.values.toList())
        assertEquals(listOf(2_000.0), out[1].laps.single().values.values.toList())
        assertEquals(listOf(3_000.0), out[2].laps.single().values.values.toList())
    }
}

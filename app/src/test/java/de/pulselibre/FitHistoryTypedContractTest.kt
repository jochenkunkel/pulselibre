package de.pulselibre

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FitHistoryTypedContractTest {
    private fun observation(
        sample: String = "sample-1",
        at: Long = 1_000L,
        value: Double = 70.0,
        received: Long? = 1_500L,
        quality: String = "PROFILE_VALID",
    ) = HistoricalObservation(
        deviceId = "band-device",
        metric = "heart_rate",
        measuredAt = Instant.ofEpochMilli(at),
        value = value,
        unit = "bpm",
        sampleId = sample,
        receivedAt = received?.let(Instant::ofEpochMilli),
        provenance = HistoricalObservation.Provenance(
            sourceFileSha256 = "a".repeat(64),
            recordOrdinal = 7,
            globalMessageNumber = 20,
            fieldNumber = 3,
            quality = quality,
            decoderVersion = "decoder-1",
            timestampOrigin = "DIRECT",
        ),
    )

    @Test fun typedSnapshotPreservesMetadataAndDerivesReducedRowsWithoutInventingSnapshot() {
        val first = observation()
        val second = observation(sample = "sample-2", at = 2_000L, value = 72.0)
        val snapshot = FitHistoryTypedWindowSnapshot(
            observations = listOf(first, second),
            available = true,
            truncated = false,
            newest = Instant.ofEpochMilli(9_000L),
            kinds = mapOf(BandRecordKind.MONITORING to 2),
            duplicates = 0,
        )
        assertEquals(listOf(first, second), snapshot.observations)
        assertEquals("band-device", snapshot.observations.first().deviceId)
        assertEquals("sample-1", snapshot.observations.first().sampleId)
        assertEquals(Instant.ofEpochMilli(1_500L), snapshot.observations.first().receivedAt)
        assertEquals("PROFILE_VALID", snapshot.observations.first().provenance?.quality)
        assertEquals("DIRECT", snapshot.observations.first().provenance?.timestampOrigin)
        assertEquals("a".repeat(64), snapshot.observations.first().provenance?.sourceFileSha256)
        assertEquals(
            listOf(ProjectionPoint(1_000L, 70.0, "bpm"), ProjectionPoint(2_000L, 72.0, "bpm")),
            snapshot.rows,
        )
        assertNull("no invented snapshot version", snapshot.snapshotVersion)
        assertEquals(FitHistoryWindowCompleteness.COMPLETE_UNPINNED, snapshot.completeness)
        assertEquals(FitHistoryWindowCompleteness.TRUNCATED, snapshot.copy(truncated = true).completeness)
        assertEquals(FitHistoryWindowCompleteness.UNAVAILABLE, snapshot.copy(available = false, observations = emptyList()).completeness)
    }

    @Test fun defaultPortTypedReadFailsExplicitlyAndReaderDelegatesToOverride() {
        val reduced = FitHistoryWindowSnapshot(
            rows = listOf(ProjectionPoint(1_000L, 70.0, "bpm")),
            available = true, truncated = false, newest = Instant.ofEpochMilli(9_000L),
            kinds = emptyMap(), duplicates = 0,
        )
        val legacy = object : FitHistoryReadPort {
            override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot = reduced
            override fun latest(request: FitHistoryLatestRequest): Instant? = null
        }
        try { legacy.readTyped(FitHistorySeriesReadRequest(BandSeries.HEART_RATE, Instant.EPOCH, Instant.ofEpochMilli(2_000L))); fail("default must not fabricate typed rows") }
        catch (_: UnsupportedOperationException) { /* expected */ }

        val typed = FitHistoryTypedWindowSnapshot(
            observations = listOf(observation()),
            available = true, truncated = false, newest = Instant.ofEpochMilli(9_000L),
            kinds = emptyMap(), duplicates = 0, snapshotVersion = 7L,
        )
        val port = object : FitHistoryReadPort {
            override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot = reduced
            override fun latest(request: FitHistoryLatestRequest): Instant? = null
            override fun readTyped(request: FitHistorySeriesReadRequest): FitHistoryTypedWindowSnapshot = typed
        }
        val reader = FitHistoryReader(port)
        assertSame(typed, reader.readTyped(Instant.EPOCH, Instant.ofEpochMilli(2_000L)))
        val window = reader.read(Instant.EPOCH, Instant.ofEpochMilli(2_000L))
        assertEquals(1, window.points.size)
        assertEquals(70, window.points.single().value)
        assertTrue(window.available)
        assertEquals(7L, typed.snapshotVersion)
    }
}

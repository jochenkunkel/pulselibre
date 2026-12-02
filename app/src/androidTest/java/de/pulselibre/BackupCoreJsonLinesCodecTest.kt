package de.pulselibre

import de.pulselibre.backup.BackupCoreJsonLinesCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.json.JSONObject

class BackupCoreJsonLinesCodecTest {
    private val codec = BackupCoreJsonLinesCodec()

    @Test fun readingRoundTripPreservesOptionalFields() {
        val record = RawExportRecord(
            deviceId = "synthetic-device",
            metric = "bpm",
            measuredAtEpochMillis = 1_234L,
            value = 72.5,
            unit = "bpm",
            sampleId = "synthetic-sample",
            receivedAtEpochMillis = 1_300L
        )

        assertEquals(record, codec.parseReading(codec.encodeReading(record)))
    }

    @Test fun readingRoundTripKeepsNullableLegacyFieldsNullable() {
        val record = RawExportRecord("synthetic-device", "spo2", 1L, 98.0, "%")
        val decoded = codec.parseReading(codec.encodeReading(record))

        assertNull(decoded.sampleId)
        assertNull(decoded.receivedAtEpochMillis)
    }

    @Test fun cursorRoundTripPreservesCommittedTimestamp() {
        val cursor = LocalSyncCursor("synthetic-device", 9_876L)

        assertEquals(cursor, codec.parseCursor(codec.encodeCursor(cursor)))
    }

    @Test fun rejectsInvalidReadingAndCursorValues() {
        val invalidReading = JSONObject()
            .put("device_id", "synthetic-device")
            .put("metric", "bpm")
            .put("measured_at_ms", -1L)
            .put("value", 72.5)
            .put("unit", "bpm")
            .toString()
        val invalidCursor = JSONObject()
            .put("device_id", "synthetic-device")
            .put("last_committed_ms", -1L)
            .toString()

        assertThrows(IllegalArgumentException::class.java) { codec.parseReading(invalidReading) }
        assertThrows(IllegalArgumentException::class.java) { codec.parseCursor(invalidCursor) }
    }
}

package de.pulselibre

import de.pulselibre.backup.BackupCoreJsonLinesCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
    @Test fun genericProvenanceRoundTripKeepsUnknownProtocolNullAndNormalizesWhitespace() {
        val unknown = StoredGenericObservationProvenance(
            deviceId = "synthetic-device",
            metric = "heart_rate",
            measuredAtEpochMillis = 1_000L,
            sampleId = "sample-1",
            provenance = GenericObservationProvenance(
                vendor = "vendor-x",
                protocol = null,
                decoderVersion = "decoder-1",
                sourceKind = GenericObservationSourceKind.HISTORY,
                qualityCode = "UNATTESTED",
                timeBasis = "DEVICE_CLOCK",
                schemaVersion = 1,
            ),
        )
        val encoded = codec.encodeGenericProvenance(unknown)
        assertEquals(unknown, codec.parseGenericProvenance(encoded))
        assertTrue("unknown protocol is persisted as JSON null, not an invented string",
            encoded.contains("\"protocol\":null"))

        val whitespace = JSONObject(encoded).put("protocol", "   \t").toString()
        val parsed = codec.parseGenericProvenance(whitespace)
        assertNull(parsed.provenance.protocol)
        assertEquals("vendor-x", parsed.provenance.vendor)

        val blankVendor = JSONObject(encoded).put("vendor", "  ").toString()
        assertNull(codec.parseGenericProvenance(blankVendor).provenance.vendor)
    }

    @Test fun genericProvenanceRejectsMalformedOrInvalidLinesWithTypedIllegalArgumentException() {
        assertThrows(IllegalArgumentException::class.java) { codec.parseGenericProvenance("not json") }
        assertThrows(IllegalArgumentException::class.java) {
            codec.parseGenericProvenance(JSONObject().put("device_id", "d").toString())
        }
        val invalid = JSONObject()
            .put("device_id", "d").put("metric", "heart_rate").put("measured_at_ms", 1L)
            .put("sample_id", "s").put("source_kind", "BOGUS").put("schema_version", 1)
            .toString()
        assertThrows(IllegalArgumentException::class.java) { codec.parseGenericProvenance(invalid) }
    }

}

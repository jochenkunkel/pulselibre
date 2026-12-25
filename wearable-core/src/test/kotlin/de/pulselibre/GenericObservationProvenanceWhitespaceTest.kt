package de.pulselibre

import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** P3-15C-8: Kotlin normalization/validation matches the Unicode whitespace contract independently of SQLite trim(). */
class GenericObservationProvenanceWhitespaceTest {
    private val whitespaceOnly = listOf(
        " ", "\t", "\n", "\r", "\u000B", "\u000C",
        "\u00A0", "\u2007", "\u202F", "\u3000",
    )

    @Test fun normalizeOptionalMapsEveryWhitespaceOnlyValueToNullAndKeepsVerbatimText() {
        for (value in whitespaceOnly) {
            assertNull("whitespace-only value must stay unknown", GenericObservationProvenance.normalizeOptional(value))
            assertEquals("\u00A0x$value\u00A0", GenericObservationProvenance.normalizeOptional("\u00A0x$value\u00A0"))
        }
        assertNull(GenericObservationProvenance.normalizeOptional(null))
        assertEquals(" vendor ", GenericObservationProvenance.normalizeOptional(" vendor "))
    }

    @Test fun constructorRejectsWhitespaceOnlyOptionalFieldsIncludingUnicodeSpaces() {
        for (value in whitespaceOnly) {
            assertThrows(IllegalArgumentException::class.java) {
                GenericObservationProvenance(vendor = value, sourceKind = GenericObservationSourceKind.HISTORY)
            }
            assertThrows(IllegalArgumentException::class.java) {
                GenericObservationProvenance(protocol = value, sourceKind = GenericObservationSourceKind.HISTORY)
            }
            assertThrows(IllegalArgumentException::class.java) {
                GenericObservationProvenance(decoderVersion = value, sourceKind = GenericObservationSourceKind.HISTORY)
            }
            assertThrows(IllegalArgumentException::class.java) {
                GenericObservationProvenance(qualityCode = value, sourceKind = GenericObservationSourceKind.LIVE)
            }
            assertThrows(IllegalArgumentException::class.java) {
                GenericObservationProvenance(timeBasis = value, sourceKind = GenericObservationSourceKind.LIVE)
            }
            val provenance = GenericObservationProvenance(
                vendor = "\u00A0acme$value", protocol = "${value}proto\u3000",
                decoderVersion = "\tdec$value", sourceKind = GenericObservationSourceKind.HISTORY,
                qualityCode = "\u202Fq$value", timeBasis = "\u2007x$value",
            )
            assertEquals("\u00A0acme$value", provenance.vendor)
            assertEquals("${value}proto\u3000", provenance.protocol)
            assertEquals("\tdec$value", provenance.decoderVersion)
            assertEquals("\u202Fq$value", provenance.qualityCode)
            assertEquals("\u2007x$value", provenance.timeBasis)
        }
    }

    @Test fun adapterToCanonicalBoundaryNormalizesUnicodeWhitespaceAndKeepsKnownSourceKind() {
        val record = WearableObservation(
            metricId = "heart_rate",
            value = WearableValue.Scalar(72.0),
            unit = "bpm",
            measuredAtEpochMillis = 1_000L,
            receivedAtEpochMillis = 1_500L,
            provenance = WearableProvenance(
                deviceId = "synthetic-device",
                protocolId = "\u00A0",
                decoderVersion = "\u3000",
                sampleId = "sample-1",
                vendor = "\u2007",
                sourceKind = GenericObservationSourceKind.HISTORY,
                qualityCode = "\u202F",
                timeBasis = "\t",
            ),
        ).toCanonicalObservationRecord()
        assertNotNull(record)
        val provenance = record!!.provenance
        assertNotNull(provenance)
        assertEquals(GenericObservationSourceKind.HISTORY, provenance!!.sourceKind)
        assertNull(provenance.vendor)
        assertNull(provenance.protocol)
        assertNull(provenance.decoderVersion)
        assertNull(provenance.qualityCode)
        assertNull(provenance.timeBasis)
    }
}

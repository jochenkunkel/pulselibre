package de.pulselibre

import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CanonicalObservationUnknownProtocolTest {
    private fun observation(provenance: WearableProvenance) =
        WearableObservation(
            metricId = "heart_rate",
            value = WearableValue.Scalar(72.0),
            unit = "bpm",
            measuredAtEpochMillis = 1_000L,
            receivedAtEpochMillis = 1_500L,
            provenance = provenance,
        )

    @Test fun missingEmptyAndWhitespaceProtocolsRemainUnknownWithoutExceptionOrInventedMetadata() {
        for (protocol in listOf("", " ", "\t\n")) {
            val record = observation(WearableProvenance(
                deviceId = "synthetic-device",
                protocolId = protocol,
                decoderVersion = " ",
                sampleId = "s-1",
                vendor = "  ",
                sourceKind = GenericObservationSourceKind.LIVE,
                qualityCode = " ",
                timeBasis = "\t",
            )).toCanonicalObservationRecord()
            assertNotNull("known source kind must not be discarded or throw for protocol '$protocol'", record)
            val provenance = record!!.provenance
            assertNotNull("known origin must stay explicit", provenance)
            assertEquals(GenericObservationSourceKind.LIVE, provenance!!.sourceKind)
            assertNull("blank protocol means unknown, no placeholder", provenance.protocol)
            assertNull(provenance.vendor)
            assertNull(provenance.decoderVersion)
            assertNull(provenance.qualityCode)
            assertNull(provenance.timeBasis)
        }
    }

    @Test fun nonBlankProtocolAndMetadataStayVerbatimAndAbsentSourceKindStaysUnattributed() {
        val record = observation(WearableProvenance(
            deviceId = "synthetic-device",
            protocolId = "vendor-protocol-v2",
            sampleId = "s-2",
            vendor = "vendor-x",
            sourceKind = GenericObservationSourceKind.HISTORY,
        )).toCanonicalObservationRecord()!!
        val provenance = record.provenance
        assertNotNull(provenance)
        assertEquals("vendor-protocol-v2", provenance!!.protocol)
        assertEquals("vendor-x", provenance.vendor)
        assertEquals(GenericObservationSourceKind.HISTORY, provenance.sourceKind)

        val unattributed = observation(WearableProvenance(
            deviceId = "synthetic-device", protocolId = " ", sampleId = "s-3",
            sourceKind = null, vendor = "should-not-be-attached",
        )).toCanonicalObservationRecord()!!
        assertNull("no source kind stays UNATTRIBUTED, no partial provenance invented", unattributed.provenance)
    }
}

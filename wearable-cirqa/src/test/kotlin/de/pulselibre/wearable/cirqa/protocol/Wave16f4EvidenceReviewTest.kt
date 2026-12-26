package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Welle 16F.4 Q8.4 review test: documents the linearization semantics (Q6) and the limits of the isolated time
 * evidence prototype (Q7). Test-only; no productive activation.
 */
class Wave16f4EvidenceReviewTest {
    @Test fun deviceClockTimeDecoderAcceptsAnyNonNegativeTimestampWithoutRealParserOrigin() {
        val decoder = CirqaDeviceClockTimeDecoder()
        val arbitrary = decoder.parseMeasurementTimestamp(
            CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
            CirqaDeviceClockField.FIT_RECORD_TIMESTAMP,
            123_456_789L,
        )!!
        assertEquals(123_456_789L, arbitrary.timestampEpochMillis)
        val observation = CirqaObservationTimeEvidence.withParsedMeasurementTime(
            receivedAtEpochMillis = 200_000_000L,
            evidence = arbitrary,
        )
        assertEquals(CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED, observation.timeBasisKind)
        assertEquals(123_456_789L, observation.canonicalMeasuredAtEpochMillisOrNull())
    }

    @Test fun internalModuleCanConstructOriginAndEvidenceFreelyWithoutDecoder() {
        // Inside the wearable-cirqa module, internal constructors/data class are directly constructible; this is
        // exactly the limit documented for 16G: binding proves internal consistency, not real parser/device origin.
        val origin = CirqaParsedTimestampOrigin(
            parserInstanceId = 42L,
            protocol = CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
            field = CirqaDeviceClockField.FIT_RECORD_TIMESTAMP,
            timestampEpochMillis = 9_000L,
        )
        val forged = CirqaParsedMeasurementTimeEvidence(
            protocol = CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
            field = CirqaDeviceClockField.FIT_RECORD_TIMESTAMP,
            timestampEpochMillis = 9_000L,
            origin = origin,
        )
        val observation = CirqaObservationTimeEvidence.withParsedMeasurementTime(
            receivedAtEpochMillis = 10_000L,
            evidence = forged,
        )
        assertEquals(CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED, observation.timeBasisKind)
        assertEquals(9_000L, observation.canonicalMeasuredAtEpochMillisOrNull())
        // A mismatching hand-written timestamp is still rejected (binding check works as specified).
        val mismatch = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L,
            deviceMeasuredEpochMillis = 9_001L,
            deviceClockEvidence = forged,
        )
        assertEquals(CirqaTimeBasisKind.UNKNOWN, mismatch.timeBasisKind)
    }

    @Test fun fileCreationEvidenceIsInternalConstructibleButStillNeverMeasurementTime() {
        val creation = CirqaFileCreationTimeEvidence(
            protocol = CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
            field = CirqaDeviceClockField.FIT_FILE_CREATION_TIME,
            fileCreationEpochMillis = 8_000L,
        )
        val observation = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L,
            deviceMeasuredEpochMillis = 8_000L,
            deviceClockEvidence = creation,
        )
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, observation.timeBasisKind)
        assertEquals(null, observation.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(8_000L, observation.fileCreationTimeEpochMillisOrNull)
    }
}

package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Welle 16F.3 Q7 (P2-16E-5): parser-bound measurement time evidence contract, isolated prototype only. */
class Wave16f3TimeEvidenceContractTest {
    private fun measurement(timestamp: Long = 9_000L, received: Long = 10_000L, processed: Long = 10_100L) =
        CirqaObservationTimeEvidence.withParsedMeasurementTime(
            receivedAtEpochMillis = received,
            processedAtEpochMillis = processed,
            evidence = cirqaPrototypeTimeDecoder().parseMeasurementTimestamp(
                CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
                CirqaDeviceClockField.FIT_RECORD_TIMESTAMP,
                timestamp,
            )!!,
        )

    @Test fun allowedParserBoundRecordTimestampIsTheOnlyConfirmedMeasurementTime() {
        val value = measurement()
        assertEquals(CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED, value.timeBasisKind)
        assertEquals(9_000L, value.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(10_000L, value.receptionTimeEpochMillis)
        assertEquals(10_100L, value.processingTimeEpochMillis)
        assertNotNull(value.confirmedMeasurementEvidenceOrNull)
        assertEquals(CirqaDeviceClockProtocol.FIT_DEVICE_TIME, value.confirmedMeasurementEvidenceOrNull!!.protocol)
        assertEquals(CirqaDeviceClockField.FIT_RECORD_TIMESTAMP, value.confirmedMeasurementEvidenceOrNull!!.field)
        assertNull(value.fileCreationTimeEpochMillisOrNull)
        assertNotEquals(value.receptionTimeEpochMillis, value.canonicalMeasuredAtEpochMillisOrNull())
        assertNotEquals(value.processingTimeEpochMillis, value.canonicalMeasuredAtEpochMillisOrNull())
    }

    @Test fun fitFileCreationTimeIsNeverAcceptedAsMeasurementTime() {
        val decoder = cirqaPrototypeTimeDecoder()
        val fileCreation = decoder.parseFileCreationTimestamp(
            CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
            CirqaDeviceClockField.FIT_FILE_CREATION_TIME,
            9_000L,
        )!!
        val withTimestamp = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L,
            processedAtEpochMillis = 10_100L,
            deviceMeasuredEpochMillis = 9_000L,
            deviceClockEvidence = fileCreation,
        )
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, withTimestamp.timeBasisKind)
        assertNull(withTimestamp.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(9_000L, withTimestamp.fileCreationTimeEpochMillisOrNull)
        assertNull(withTimestamp.confirmedMeasurementEvidenceOrNull)

        val withoutMeasured = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L,
            processedAtEpochMillis = 10_100L,
            deviceMeasuredEpochMillis = null,
            deviceClockEvidence = fileCreation,
        )
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, withoutMeasured.timeBasisKind)
        assertNull(withoutMeasured.canonicalMeasuredAtEpochMillisOrNull())

        // Unchanged 16E-original shape: freely constructed file-creation pair must stay reception-only.
        val legacyFileCreation = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L,
            processedAtEpochMillis = 10_100L,
            deviceMeasuredEpochMillis = 9_000L,
            deviceClockEvidence = CirqaConfirmedProtocolTimestamp(
                CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
                CirqaDeviceClockField.FIT_FILE_CREATION_TIME,
            ),
        )
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, legacyFileCreation.timeBasisKind)
        assertNull(legacyFileCreation.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(CirqaObservationTimeEvidence(receivedAtEpochMillis = 10_000L).timeBasisKind,
            legacyFileCreation.timeBasisKind)
    }

    @Test fun invalidProtocolFieldCombinationsAndMissingEvidenceAreRejected() {
        val decoder = cirqaPrototypeTimeDecoder()
        assertNull("file creation field is not a measurement field",
            decoder.parseMeasurementTimestamp(CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
                CirqaDeviceClockField.FIT_FILE_CREATION_TIME, 9_000L))
        assertNull("record timestamp is not a file-creation field",
            decoder.parseFileCreationTimestamp(CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
                CirqaDeviceClockField.FIT_RECORD_TIMESTAMP, 9_000L))
        assertNull(decoder.parseMeasurementTimestamp(CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
            CirqaDeviceClockField.FIT_RECORD_TIMESTAMP, -1L))
        assertNull(decoder.parseFileCreationTimestamp(CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
            CirqaDeviceClockField.FIT_FILE_CREATION_TIME, -1L))

        val noEvidence = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L, deviceMeasuredEpochMillis = 9_000L,
        )
        assertEquals(CirqaTimeBasisKind.UNKNOWN, noEvidence.timeBasisKind)
        assertNull(noEvidence.canonicalMeasuredAtEpochMillisOrNull())

        val timestampWithoutEvidence = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L, deviceMeasuredEpochMillis = 9_000L, deviceClockEvidence = null,
        )
        assertEquals(CirqaTimeBasisKind.UNKNOWN, timestampWithoutEvidence.timeBasisKind)
        assertNull(timestampWithoutEvidence.canonicalMeasuredAtEpochMillisOrNull())

        val legacyRecordPair = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L, deviceMeasuredEpochMillis = 9_000L,
            deviceClockEvidence = CirqaConfirmedProtocolTimestamp(
                CirqaDeviceClockProtocol.FIT_DEVICE_TIME, CirqaDeviceClockField.FIT_RECORD_TIMESTAMP,
            ),
        )
        assertEquals("free enum pair is not parser provenance", CirqaTimeBasisKind.UNKNOWN, legacyRecordPair.timeBasisKind)
        assertNull(legacyRecordPair.canonicalMeasuredAtEpochMillisOrNull())

        // A valid parsed evidence cannot be combined with a different timestamp.
        val evidence = decoder.parseMeasurementTimestamp(
            CirqaDeviceClockProtocol.FIT_DEVICE_TIME, CirqaDeviceClockField.FIT_RECORD_TIMESTAMP, 9_000L,
        )!!
        val mismatched = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L, deviceMeasuredEpochMillis = 9_001L, deviceClockEvidence = evidence,
        )
        assertEquals(CirqaTimeBasisKind.UNKNOWN, mismatched.timeBasisKind)
        assertNull("mismatched timestamp must never become canonical measured time",
            mismatched.canonicalMeasuredAtEpochMillisOrNull())
        assertNull(mismatched.confirmedMeasurementEvidenceOrNull)

        val noDeviceTimeWithEvidence = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L, deviceMeasuredEpochMillis = null, deviceClockEvidence = evidence,
        )
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, noDeviceTimeWithEvidence.timeBasisKind)
        assertNull(noDeviceTimeWithEvidence.canonicalMeasuredAtEpochMillisOrNull())
    }

    @Test fun receptionAndProcessingTimesAreNeverConvertedToDeviceMeasurementTime() {
        val receptionOnly = CirqaObservationTimeEvidence.receptionAndProcessing(
            receivedAtEpochMillis = 5_000L, processedAtEpochMillis = 5_250L,
        )
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, receptionOnly.timeBasisKind)
        assertNull(receptionOnly.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(5_000L, receptionOnly.receptionTimeEpochMillis)
        assertEquals(5_250L, receptionOnly.processingTimeEpochMillis)

        val claimedReception = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 5_000L, processedAtEpochMillis = 5_250L, deviceMeasuredEpochMillis = 5_000L,
        )
        assertEquals(CirqaTimeBasisKind.UNKNOWN, claimedReception.timeBasisKind)
        assertNull("reception time cannot be declared device time without parser evidence",
            claimedReception.canonicalMeasuredAtEpochMillisOrNull())

        val fileCreation = cirqaPrototypeTimeDecoder().parseFileCreationTimestamp(
            CirqaDeviceClockProtocol.FIT_DEVICE_TIME, CirqaDeviceClockField.FIT_FILE_CREATION_TIME, 5_000L,
        )!!
        val processingAsDevice = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 5_000L, processedAtEpochMillis = 5_250L,
            deviceMeasuredEpochMillis = 5_250L, deviceClockEvidence = fileCreation,
        )
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, processingAsDevice.timeBasisKind)
        assertNull(processingAsDevice.canonicalMeasuredAtEpochMillisOrNull())
    }

    @Test fun backwardClockLateDataRetransmissionReconnectAndRestartNeverFabricateTime() {
        val backward = measurement(timestamp = 8_000L, received = 10_000L, processed = 10_100L)
        assertEquals(CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED, backward.timeBasisKind)
        assertEquals(8_000L, backward.canonicalMeasuredAtEpochMillisOrNull())
        val earlierStill = measurement(timestamp = 7_000L, received = 10_000L, processed = 10_200L)
        assertEquals(7_000L, earlierStill.canonicalMeasuredAtEpochMillisOrNull())

        // Late arrival does not replace the device timestamp with reception/processing time.
        val late = measurement(timestamp = 8_000L, received = 1_800_000_000_000L, processed = 1_800_000_000_050L)
        assertEquals(8_000L, late.canonicalMeasuredAtEpochMillisOrNull())
        assertNotEquals(1_800_000_000_000L, late.canonicalMeasuredAtEpochMillisOrNull())

        // Retransmission/reconnect/restart model: each parser run binds the same parsed field value explicitly; no
        // in-memory state or clock is invented, and an evidence object from one timestamp cannot be rebound.
        val retransmitted = measurement(timestamp = 8_000L)
        val reconnected = measurement(timestamp = 8_000L, received = 10_000L, processed = 10_500L)
        val restartedDecoder = cirqaPrototypeTimeDecoder()
        val restartedEvidence = restartedDecoder.parseMeasurementTimestamp(
            CirqaDeviceClockProtocol.FIT_DEVICE_TIME, CirqaDeviceClockField.FIT_RECORD_TIMESTAMP, 8_000L,
        )!!
        val restarted = CirqaObservationTimeEvidence.withParsedMeasurementTime(
            receivedAtEpochMillis = 10_000L, evidence = restartedEvidence,
        )
        assertEquals(8_000L, retransmitted.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(8_000L, reconnected.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(8_000L, restarted.canonicalMeasuredAtEpochMillisOrNull())
        val rebound = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 10_000L, deviceMeasuredEpochMillis = 8_001L, deviceClockEvidence = restartedEvidence,
        )
        assertEquals(CirqaTimeBasisKind.UNKNOWN, rebound.timeBasisKind)
        assertNull(rebound.canonicalMeasuredAtEpochMillisOrNull())
        assertTrue(restartedEvidence.timestampEpochMillis == 8_000L)
        assertFalse((restartedEvidence as CirqaDeviceClockEvidence) is CirqaFileCreationTimeEvidence)
    }
}

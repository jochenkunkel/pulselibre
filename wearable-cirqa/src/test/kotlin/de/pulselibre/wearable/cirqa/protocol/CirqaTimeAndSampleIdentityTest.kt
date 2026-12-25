package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaTimeAndSampleIdentityTest {
    @Test fun receptionAndProcessingTimeAreNeverReportedAsDeviceMeasurementTime() {
        val receptionOnly = CirqaObservationTimeEvidence.receptionAndProcessing(
            receivedAtEpochMillis = 5_000L, processedAtEpochMillis = 5_250L,
        )
        assertEquals(CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY, receptionOnly.timeBasisKind)
        assertNull("reception time must not become a canonical measured timestamp",
            receptionOnly.canonicalMeasuredAtEpochMillisOrNull())
        assertNotEquals(receptionOnly.receivedAtEpochMillis, receptionOnly.canonicalMeasuredAtEpochMillisOrNull())

        val unprovenDeviceTime = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 5_000L, processedAtEpochMillis = 5_250L,
            deviceMeasuredEpochMillis = 4_900L, deviceClockBasis = " ",
        )
        assertEquals(CirqaTimeBasisKind.UNKNOWN, unprovenDeviceTime.timeBasisKind)
        assertNull(unprovenDeviceTime.canonicalMeasuredAtEpochMillisOrNull())

        val proven = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 5_000L, processedAtEpochMillis = 5_250L,
            deviceMeasuredEpochMillis = 4_900L, deviceClockBasis = "DEVICE_CLOCK_EXPLICIT",
        )
        assertEquals(CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED, proven.timeBasisKind)
        assertEquals(4_900L, proven.canonicalMeasuredAtEpochMillisOrNull())
        assertNotEquals(proven.receivedAtEpochMillis, proven.canonicalMeasuredAtEpochMillisOrNull())
        assertNotEquals(proven.processedAtEpochMillis, proven.canonicalMeasuredAtEpochMillisOrNull())
    }

    @Test fun sampleIdCandidatesExposeCollisionsAndStabilityLimitsForDecisionMatrix() {
        // Device-provided ID requires actual evidence and never fabricates one.
        assertNull(CirqaSampleIdentityPrototypes.deviceProvidedEventId("dev", " "))
        val event = CirqaSampleIdentityPrototypes.deviceProvidedEventId("dev", "evt-17")!!
        assertEquals(event, CirqaSampleIdentityPrototypes.deviceProvidedEventId("dev", "evt-17"))
        assertNotEquals(event, CirqaSampleIdentityPrototypes.deviceProvidedEventId("other-dev", "evt-17"))

        // Session monotonic sequence survives same-millisecond identical values within one session but not across
        // process restarts/retransmissions without a stable device identifier.
        val s1 = CirqaSampleIdentityPrototypes.sessionSequence("dev", "session-a", 1)!!
        val s2 = CirqaSampleIdentityPrototypes.sessionSequence("dev", "session-a", 2)!!
        assertNotEquals("multiple events in same millisecond need distinct IDs", s1, s2)
        assertNotEquals("process restart changes nonce", s1,
            CirqaSampleIdentityPrototypes.sessionSequence("dev", "session-b", 1))
        assertNotEquals("device switch changes key scope", s1,
            CirqaSampleIdentityPrototypes.sessionSequence("other-dev", "session-a", 1))
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("dev", "session-a", -1))

        // Reception-millisecond key collides for two same-service/same-metric events in one millisecond.
        val rx1 = CirqaSampleIdentityPrototypes.receptionMillisServiceMetric("dev", 6, "heart_rate", 1_000L)!!
        val rx2 = CirqaSampleIdentityPrototypes.receptionMillisServiceMetric("dev", 6, "heart_rate", 1_000L)!!
        assertEquals("reception-millisecond key cannot separate same-ms events", rx1, rx2)
        assertNotEquals(rx1, CirqaSampleIdentityPrototypes.receptionMillisServiceMetric("dev", 6, "resting_heart_rate", 1_000L))
        // Clock correction changes a reception-derived ID, so retransmission is not stable under clock changes.
        assertNotEquals(rx1, CirqaSampleIdentityPrototypes.receptionMillisServiceMetric("dev", 6, "heart_rate", 999L))

        // Content fingerprint collapses two distinct real events with identical values.
        val content1 = CirqaSampleIdentityPrototypes.contentValueFingerprint("dev", 6, "72")!!
        val content2 = CirqaSampleIdentityPrototypes.contentValueFingerprint("dev", 6, "72")!!
        assertEquals("identical values in distinct events collide by content", content1, content2)
        assertNotEquals(content1, CirqaSampleIdentityPrototypes.contentValueFingerprint("dev", 6, "73"))

        // Generic sample IDs share the canonical namespace with FIT provenance; overlap is detectable/rejected.
        val fitId = "a".repeat(64)
        assertTrue(CirqaSampleIdentityPrototypes.overlapsFitSampleId(fitId, setOf(fitId)))
        assertFalse(CirqaSampleIdentityPrototypes.overlapsFitSampleId(event, setOf(fitId)))
    }
}

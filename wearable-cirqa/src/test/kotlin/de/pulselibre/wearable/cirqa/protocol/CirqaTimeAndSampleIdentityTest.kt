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
            deviceMeasuredEpochMillis = 4_900L, deviceClockEvidence = null,
        )
        assertEquals(CirqaTimeBasisKind.UNKNOWN, unprovenDeviceTime.timeBasisKind)
        assertNull(unprovenDeviceTime.canonicalMeasuredAtEpochMillisOrNull())
        assertEquals(5_000L, unprovenDeviceTime.receptionTimeEpochMillis)
        assertEquals(5_250L, unprovenDeviceTime.processingTimeEpochMillis)

        // Welle 16F.3 Q7: a freely constructed legacy pair is not parser provenance and never confirms.
        val legacyPair = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = 5_000L, processedAtEpochMillis = 5_250L,
            deviceMeasuredEpochMillis = 4_900L,
            deviceClockEvidence = CirqaConfirmedProtocolTimestamp(
                CirqaDeviceClockProtocol.FIT_DEVICE_TIME, CirqaDeviceClockField.FIT_RECORD_TIMESTAMP
            ),
        )
        assertEquals(CirqaTimeBasisKind.UNKNOWN, legacyPair.timeBasisKind)
        assertNull(legacyPair.canonicalMeasuredAtEpochMillisOrNull())

        val importedEvidence = CirqaDeviceClockTimeDecoder()
            .parseMeasurementTimestamp(CirqaDeviceClockProtocol.FIT_DEVICE_TIME,
                CirqaDeviceClockField.FIT_RECORD_TIMESTAMP, 4_900L)!!
        val proven = CirqaObservationTimeEvidence.withParsedMeasurementTime(
            receivedAtEpochMillis = 5_000L, processedAtEpochMillis = 5_250L, evidence = importedEvidence,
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

    @Test fun sessionNonceAndMonotonicOrdinalCoverSameMsParallelSessionsRestartAndOverflow() {
        val first = CirqaSessionSequencePrototype("dev", "nonce-a")
        val a0 = first.issueSampleId()!!
        val a1 = first.issueSampleId()!!
        val a2 = first.issueSampleId()!!
        assertEquals(3, setOf(a0, a1, a2).size)
        // Same instant/values still get distinct IDs within one session; backward clock changes nothing (no clock input).
        assertNotEquals(a1, CirqaSessionIdentityForClock.fakeReception("dev", 6, "heart_rate", 1_000L))

        // Parallel session on the same device has a different nonce and never collides.
        val parallel = CirqaSessionSequencePrototype("dev", "nonce-b")
        assertNotEquals(a0, parallel.issueSampleId())
        // Process restart/new nonce changes the ID (cannot detect retransmission across restart without device ID).
        val restarted = CirqaSessionSequencePrototype("dev", "nonce-a")
        assertEquals("same nonce replayed after restart is identifiable as duplicate only if caller preserves nonce", a0, restarted.issueSampleId())
        assertNotEquals(a0, CirqaSessionSequencePrototype("dev", "nonce-restart").issueSampleId())
        // Different devices never collide.
        assertNotEquals(a0, CirqaSessionSequencePrototype("other", "nonce-a").issueSampleId())

        // Sequence boundary: MAX_SESSION_ORDINAL is valid, the next issue is exhausted/null without overflow.
        val boundary = CirqaSessionSequencePrototype("dev", "nonce-boundary")
        boundary.setNextOrdinalForTest(CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL)
        assertFalse(boundary.exhausted)
        val last = boundary.issueSampleId()
        assertTrue(last != null && last.endsWith(":${CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL}"))
        assertTrue(boundary.exhausted)
        assertNull(boundary.issueSampleId())
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("dev", "nonce", -1L))
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("dev", "nonce", Long.MAX_VALUE))
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("", "nonce", 0L))
        assertNull(CirqaSampleIdentityPrototypes.sessionSequence("dev", " ", 0L))
    }

    @Test fun fitOverlapAndDeviceSwitchRemainExplicitlyScoped() {
        val fitId = "fit".repeat(16)
        val session = CirqaSessionSequencePrototype("dev-a", "nonce-1")
        val a = session.issueSampleId()!!
        assertFalse(CirqaSampleIdentityPrototypes.overlapsFitSampleId(a, setOf(fitId)))
        assertTrue(CirqaSampleIdentityPrototypes.overlapsFitSampleId(fitId, setOf(fitId)))
        assertEquals(a, CirqaSessionSequencePrototype("dev-a", "nonce-1").issueSampleId())
        assertNotEquals(a, CirqaSessionSequencePrototype("dev-b", "nonce-1").issueSampleId())
    }
}

private object CirqaSessionIdentityForClock {
    fun fakeReception(deviceId: String, service: Int, metric: String, receivedAt: Long): String? =
        CirqaSampleIdentityPrototypes.receptionMillisServiceMetric(deviceId, service, metric, receivedAt)
}

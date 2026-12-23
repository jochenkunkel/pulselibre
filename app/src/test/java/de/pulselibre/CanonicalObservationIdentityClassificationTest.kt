package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM contract cases for the existing canonical primary key; no production behavior is changed by this test. */
class CanonicalObservationIdentityClassificationTest {
    private fun record(
        device: String = "dev-a",
        metric: String = "heart_rate",
        at: Long = 1_000L,
        value: Double = 72.0,
        unit: String = "bpm",
        sample: String = "s-1",
        received: Long? = 1_100L,
    ) = CanonicalObservationRecord(device, metric, at, value, unit, sample, received)

    @Test fun exactRepeatIsAnIdenticalDuplicate() {
        val a = record()
        assertEquals(
            listOf(CanonicalObservationBatchCase.New(a), CanonicalObservationBatchCase.IdenticalDuplicate(a)),
            classifyCanonicalObservationBatch(listOf(a, a.copy())),
        )
    }

    @Test fun sameIdentityDifferentValueUnitOrReceivedTimeIsAConflict() {
        val first = record()
        val value = record(value = 73.0)
        val unit = record(unit = "count")
        val received = record(received = 1_200L)
        val cases = classifyCanonicalObservationBatch(listOf(first, value, unit, received))
        assertEquals(setOf("value"), (cases[1] as CanonicalObservationBatchCase.IdentityConflict).differingFields)
        assertEquals(setOf("unit"), (cases[2] as CanonicalObservationBatchCase.IdentityConflict).differingFields)
        assertEquals(setOf("receivedAtEpochMillis"), (cases[3] as CanonicalObservationBatchCase.IdentityConflict).differingFields)
        assertTrue(cases.drop(1).all { it is CanonicalObservationBatchCase.IdentityConflict })
    }

    @Test fun identityDimensionsSeparateDevicesMetricsTimesAndSampleIds() {
        val base = record()
        val cases = classifyCanonicalObservationBatch(listOf(
            base,
            record(device = "dev-b"),
            record(metric = "speed", unit = "m/s"),
            record(at = 2_000L),
            record(sample = "s-2"),
            record(sample = ""),
        ))
        assertTrue(cases.all { it is CanonicalObservationBatchCase.New })
    }

    @Test fun sameTimeSameDeviceDifferentMetricsAndDifferentDevicesAreNotConflicts() {
        val cases = classifyCanonicalObservationBatch(listOf(
            record(device = "dev-a", metric = "steps", unit = "count", sample = ""),
            record(device = "dev-b", metric = "steps", unit = "count", sample = ""),
            record(device = "dev-a", metric = "speed", unit = "m/s", sample = ""),
        ))
        assertEquals(3, cases.count { it is CanonicalObservationBatchCase.New })
    }

    @Test fun missingSampleIdCollapsesSameDeviceMetricAndTimeIntoOneIdentity() {
        val first = record(sample = "", value = 10.0, unit = "count")
        val duplicate = first.copy()
        val conflict = first.copy(value = 11.0)
        val cases = classifyCanonicalObservationBatch(listOf(first, duplicate, conflict))
        assertTrue(cases[0] is CanonicalObservationBatchCase.New)
        assertTrue(cases[1] is CanonicalObservationBatchCase.IdenticalDuplicate)
        val conflictCase = cases[2] as CanonicalObservationBatchCase.IdentityConflict
        assertEquals(setOf("value"), conflictCase.differingFields)
    }

    @Test fun invalidRecordsAreSeparatedFromDuplicatesAndConflicts() {
        val cases = classifyCanonicalObservationBatch(listOf(
            record(device = " "),
            record(metric = ""),
            record(unit = " "),
            record(at = -1L),
            record(value = Double.NaN),
            record(received = -1L),
            record(),
        ))
        assertEquals(List(6) { CanonicalObservationBatchCase.Invalid::class }, cases.take(6).map { it::class })
        assertTrue(cases.last() is CanonicalObservationBatchCase.New)
        assertEquals("non-finite value", (cases[4] as CanonicalObservationBatchCase.Invalid).reason)
    }
}

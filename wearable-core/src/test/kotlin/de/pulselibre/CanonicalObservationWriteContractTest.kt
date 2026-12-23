package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalObservationWriteContractTest {
    private fun record(
        device: String = "virtual-synthetic-alpha",
        metric: String = "heart_rate",
        at: Long = 1_000L,
        value: Double = 72.0,
        unit: String = "bpm",
        sample: String = "s-1",
        received: Long? = 1_500L,
    ) = CanonicalObservationRecord(device, metric, at, value, unit, sample, received)

    @Test fun classifiesPerRecordInsertDuplicateConflictAndInvalidAgainstExistingRows() {
        val existing = listOf(record())
        val report = CanonicalObservationWriteContract.classify(
            listOf(
                record(sample = "new"),
                record(), // exact duplicate
                record(value = 73.0, sample = "s-1"), // same identity, changed value
                record(device = " "),
                record(value = Double.NaN),
                record(received = -1L),
            ),
            existing = existing,
        )
        assertEquals(6, report.outcomes.size)
        assertTrue(report.outcomes[0] is CanonicalObservationWriteOutcome.Inserted)
        assertTrue(report.outcomes[1] is CanonicalObservationWriteOutcome.IdenticalDuplicate)
        val conflict = report.outcomes[2] as CanonicalObservationWriteOutcome.IdentityConflict
        assertEquals(setOf(CanonicalConflictField.VALUE), conflict.differingFields)
        assertTrue(report.outcomes[3] is CanonicalObservationWriteOutcome.Invalid)
        assertTrue(report.outcomes[4] is CanonicalObservationWriteOutcome.Invalid)
        assertTrue(report.outcomes[5] is CanonicalObservationWriteOutcome.Invalid)
        assertEquals(1, report.insertedCount)
        assertEquals(1, report.identicalDuplicateCount)
        assertEquals(1, report.conflictCount)
        assertEquals(3, report.invalidCount)
        assertEquals(0, report.storageFailureCount)
        assertTrue(report.wouldRequireRollback)
    }

    @Test fun contradictoryRecordsWithinOneImportKeepFirstAsExistingAndNeverTreatAsDuplicate() {
        val first = record(sample = "same-import", value = 70.0)
        val report = CanonicalObservationWriteContract.classify(listOf(
            first,
            first.copy(),
            first.copy(unit = "count"),
            first.copy(receivedAtEpochMillis = 1_600L),
            first.copy(value = 71.0),
        ))
        assertTrue(report.outcomes[0] is CanonicalObservationWriteOutcome.Inserted)
        assertTrue(report.outcomes[1] is CanonicalObservationWriteOutcome.IdenticalDuplicate)
        assertEquals(setOf(CanonicalConflictField.UNIT), (report.outcomes[2] as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
        assertEquals(setOf(CanonicalConflictField.RECEIVED_AT), (report.outcomes[3] as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
        assertEquals(setOf(CanonicalConflictField.VALUE), (report.outcomes[4] as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
        assertEquals(1, report.insertedCount)
        assertEquals(1, report.identicalDuplicateCount)
        assertEquals(3, report.conflictCount)
        assertTrue(report.wouldRequireRollback)
    }

    @Test fun missingSampleIdIsExplicitPolicyAndDoesNotSilentlyBecomeAClaim() {
        val a = record(sample = "", value = 10.0, unit = "steps")
        val b = record(sample = "", value = 11.0, unit = "steps")
        val defaultReport = CanonicalObservationWriteContract.classify(listOf(a, b))
        assertTrue(defaultReport.outcomes[0] is CanonicalObservationWriteOutcome.Inserted)
        assertTrue("existing blank-key behavior is visible as conflict, not duplicate",
            defaultReport.outcomes[1] is CanonicalObservationWriteOutcome.IdentityConflict)
        val strict = CanonicalObservationWriteContract.classify(listOf(a, b), requireSampleId = true)
        assertTrue(strict.outcomes.all { it is CanonicalObservationWriteOutcome.Invalid && it.reason == "missing sample ID" })
        assertEquals(0, strict.insertedCount)
        assertEquals(2, strict.invalidCount)
    }

    @Test fun provenanceDifferencesAreClassifiedAsIdentityConflictNotDuplicates() {
        val prov = GenericObservationProvenance(
            vendor = "acme", protocol = "acme-v1", sourceKind = GenericObservationSourceKind.HISTORY,
            decoderVersion = "d1", qualityCode = "UNATTESTED", timeBasis = "DEVICE_CLOCK", schemaVersion = 1,
        )
        val withProv = record(sample = "prov").copy(provenance = prov)
        val duplicate = CanonicalObservationWriteContract.classify(listOf(withProv, withProv.copy()))
        assertTrue(duplicate.outcomes[0] is CanonicalObservationWriteOutcome.Inserted)
        assertTrue(duplicate.outcomes[1] is CanonicalObservationWriteOutcome.IdenticalDuplicate)
        assertFalse(duplicate.wouldRequireRollback)

        val otherProv = withProv.copy(provenance = prov.copy(decoderVersion = "d2"))
        val changed = CanonicalObservationWriteContract.classify(listOf(withProv, otherProv.copy(provenance = otherProv.provenance)))
        val conflict = changed.outcomes[1] as CanonicalObservationWriteOutcome.IdentityConflict
        assertEquals(setOf(CanonicalConflictField.PROVENANCE), conflict.differingFields)

        val existingUnprovenanced = record(sample = "prov")
        val wouldBackfill = CanonicalObservationWriteContract.classify(
            listOf(withProv), existing = listOf(existingUnprovenanced)
        )
        assertEquals(setOf(CanonicalConflictField.PROVENANCE),
            (wouldBackfill.outcomes.single() as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)

        val loseProvenance = CanonicalObservationWriteContract.classify(
            listOf(record(sample = "prov")), existing = listOf(withProv)
        )
        assertEquals(setOf(CanonicalConflictField.PROVENANCE),
            (loseProvenance.outcomes.single() as CanonicalObservationWriteOutcome.IdentityConflict).differingFields)
    }

    @Test fun rolledBackReportNeverConfirmsPlannedInsertsAsPersisted() {
        val plan = CanonicalObservationWriteContract.classify(listOf(record(sample = "a"), record(sample = "b")))
        val rolledBack = CanonicalObservationWriteContract.rolledBackReport(
            plan, "storage_failure", failedIndex = 1, failedOperation = "insert",
        )
        assertEquals(0, rolledBack.insertedCount)
        assertEquals(1, rolledBack.rolledBackCount)
        assertEquals(1, rolledBack.storageFailureCount)
        assertEquals(0, rolledBack.persistedCount)
        assertEquals(false, rolledBack.committed)
        assertTrue(rolledBack.wouldRequireRollback)
        assertTrue(rolledBack.outcomes[0] is CanonicalObservationWriteOutcome.RolledBack)
        assertTrue(rolledBack.outcomes[1] is CanonicalObservationWriteOutcome.StorageFailure)
        assertTrue(rolledBack.outcomes.none { it is CanonicalObservationWriteOutcome.Inserted })
    }

    @Test fun storageFailureOutcomeIsSeparateAndBlocksAtomicCommit() {
        val report = CanonicalObservationWriteReport(listOf(
            CanonicalObservationWriteOutcome.Inserted(record()),
            CanonicalObservationWriteOutcome.StorageFailure(index = 1, operation = "insert"),
        ))
        assertEquals(1, report.insertedCount)
        assertEquals(1, report.storageFailureCount)
        assertEquals(0, report.conflictCount)
        assertTrue(report.wouldRequireRollback)
        assertFalse(CanonicalObservationWriteReport(listOf(
            CanonicalObservationWriteOutcome.Inserted(record()),
        )).wouldRequireRollback)
    }
}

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

    @Test fun submittedRecordContractSeparatesRecordsFromTechnicalFailuresForZeroOneTwoAndN() {
        val empty = CanonicalObservationWriteContract.classify(emptyList())
        assertEquals(0, empty.submittedRecordCount)
        assertEquals(0, empty.recordOutcomeCount)
        assertEquals(0, empty.uncommittedRecordCount)
        assertEquals(0, empty.unaccountedRecordCount)

        val one = CanonicalObservationWriteContract.classify(listOf(record(sample = "one")))
        assertEquals(1, one.submittedRecordCount)
        assertEquals(1, one.recordOutcomeCount)
        assertEquals(1, one.outcomes.count { it.record != null })
        assertEquals(1, one.persistedCount)
        assertEquals(0, one.uncommittedRecordCount)
        assertEquals(0, one.technicalFailures.size)
        assertEquals(0, one.unaccountedRecordCount)

        val two = CanonicalObservationWriteContract.classify(listOf(record(sample = "a"), record(sample = "b")))
        val rolledBack = CanonicalObservationWriteContract.rolledBackReport(two, "commit_failure", failedOperation = "commit")
        assertEquals(2, rolledBack.submittedRecordCount)
        assertEquals(2, rolledBack.recordOutcomeCount)
        assertEquals(2, rolledBack.outcomes.count { it.record != null })
        assertEquals(3, rolledBack.outcomes.size)
        assertEquals(0, rolledBack.persistedCount)
        assertEquals(2, rolledBack.rolledBackCount)
        assertEquals(2, rolledBack.confirmedNotPersistedCount)
        assertEquals(2, rolledBack.uncommittedRecordCount)
        assertEquals(1, rolledBack.transactionFailureCount)
        assertEquals(0, rolledBack.helperLifecycleFailureCount)
        assertEquals(0, rolledBack.unaccountedRecordCount)

        val n = CanonicalObservationWriteContract.classify(
            listOf(
                record(sample = "n-new"),
                record(sample = "n-existing"), // duplicate against existing below
                record(sample = "n-existing", value = 73.0), // identity conflict
                record(sample = "n-invalid", device = " "),
                record(sample = "n-new-2"),
            ),
            existing = listOf(record(sample = "n-existing")),
        )
        assertEquals(5, n.submittedRecordCount)
        assertEquals(5, n.recordOutcomeCount)
        assertEquals(5, n.outcomes.count { it.record != null })
        assertEquals(2, n.insertedCount)
        assertEquals(1, n.identicalDuplicateCount)
        assertEquals(1, n.conflictCount)
        assertEquals(1, n.invalidCount)
        assertEquals(0, n.unaccountedRecordCount)
    }

    @Test fun uncertainAndRecordFailureReportsCarryRecordsAndTypedTechnicalCategories() {
        val plan = CanonicalObservationWriteContract.classify(listOf(record(sample = "r1"), record(sample = "r2")))
        val recordFailure = CanonicalObservationWriteContract.rolledBackReport(
            plan, "storage_failure", failedIndex = 1, failedOperation = "insert",
        )
        assertEquals(2, recordFailure.submittedRecordCount)
        assertEquals(2, recordFailure.recordOutcomeCount)
        assertEquals(2, recordFailure.outcomes.count { it.record != null })
        assertEquals(1, recordFailure.rolledBackCount)
        assertEquals(1, recordFailure.recordStorageFailureCount)
        assertEquals(2, recordFailure.confirmedNotPersistedCount)
        assertEquals(0, recordFailure.persistenceUncertainCount)
        assertEquals(0, recordFailure.transactionFailureCount)
        val failed = recordFailure.outcomes[1] as CanonicalObservationWriteOutcome.StorageFailure
        assertEquals(CanonicalWriteFailureCategory.RECORD_OPERATION, failed.category)
        assertEquals("r2", failed.record?.sampleId)
        assertEquals(0, recordFailure.unaccountedRecordCount)

        val uncertain = CanonicalObservationWriteContract.uncertainReport(plan, "commit_failure", failedOperation = "commit")
        assertEquals(2, uncertain.submittedRecordCount)
        assertEquals(2, uncertain.recordOutcomeCount)
        assertEquals(2, uncertain.outcomes.count { it.record != null })
        assertEquals(2, uncertain.persistenceUncertainCount)
        assertEquals(0, uncertain.rolledBackCount)
        assertEquals(0, uncertain.insertedCount)
        assertEquals(0, uncertain.persistedCount)
        assertEquals(0, uncertain.confirmedNotPersistedCount)
        assertEquals(2, uncertain.uncommittedRecordCount)
        assertEquals(1, uncertain.transactionFailureCount)
        assertEquals(CanonicalWriteFailureCategory.TRANSACTION, uncertain.transactionFailures.single().category)
        assertEquals(0, uncertain.unaccountedRecordCount)

        val closed = CanonicalObservationWriteContract.rolledBackReport(plan, "storage_failure", failedOperation = "closed")
        assertEquals(2, closed.submittedRecordCount)
        assertEquals(2, closed.outcomes.count { it.record != null })
        assertEquals(1, closed.helperLifecycleFailureCount)
        assertEquals(0, closed.transactionFailureCount)
        assertEquals(CanonicalWriteFailureCategory.HELPER_LIFECYCLE, closed.helperLifecycleFailures.single().category)

        val openOrMigrate = CanonicalObservationWriteContract.rolledBackReport(
            plan, "storage_failure", failedOperation = "open_or_migrate",
        )
        assertEquals(1, openOrMigrate.transactionFailureCount)
        assertEquals(0, openOrMigrate.helperLifecycleFailureCount)

        val helper = CanonicalObservationWriteOutcome.StorageFailure(
            null, "helper_close_failure", category = CanonicalWriteFailureCategory.HELPER_LIFECYCLE,
        )
        val technical = CanonicalObservationWriteReport(
            closed.outcomes + listOf(openOrMigrate.transactionFailures.single(), helper),
            committed = false, cancelled = false, submittedRecordCount = 2,
        )
        assertEquals(2, technical.submittedRecordCount)
        assertEquals(2, technical.outcomes.count { it.record != null })
        assertEquals(1, technical.transactionFailureCount)
        assertEquals(2, technical.helperLifecycleFailureCount)
        assertEquals(0, technical.unaccountedRecordCount)
    }

    @Test fun unknownTechnicalOperationStaysOtherAndDoesNotBecomeSubmittedRecord() {
        val plan = CanonicalObservationWriteContract.classify(listOf(record(sample = "x")))
        val report = CanonicalObservationWriteContract.rolledBackReport(
            plan, "storage_failure", failedOperation = "mystery_operation",
        )
        assertEquals(1, report.submittedRecordCount)
        assertEquals(1, report.outcomes.count { it.record != null })
        assertEquals(0, report.transactionFailureCount)
        assertEquals(0, report.helperLifecycleFailureCount)
        assertEquals(1, report.otherTechnicalFailures.size)
        assertEquals(CanonicalWriteFailureCategory.OTHER_TECHNICAL, report.otherTechnicalFailures.single().category)
        assertEquals(0, report.unaccountedRecordCount)
    }
}

package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Welle 16H.1 Q1 (P1-16G-1): pure contract tests for honest rollback-failure classification, retained technical
 * metadata and record/technical separation. No production I/O is performed here.
 */
class Wave16h1OutcomeContractTest {
    private fun record(sample: String, at: Long = 1_000L) = CanonicalObservationRecord(
        deviceId = "w16h1-device", metric = "heart_rate", measuredAtEpochMillis = at,
        value = 72.0, unit = "bpm", sampleId = sample, receivedAtEpochMillis = at + 100L,
    )

    @Test fun failedRollbackNeverTurnsIndexedOrEarlierInsertedRecordsIntoConfirmedLoss() {
        val plan = CanonicalObservationWriteContract.classify(listOf(
            record("a"), record("b"), record("c"),
        ))
        val report = CanonicalObservationWriteContract.uncertainReport(
            plan, "rollback_failure", failedIndex = 1, failedOperation = "insert_provenance",
        )
        assertTrue(report.outcomes[0] is CanonicalObservationWriteOutcome.PersistenceUncertain)
        val failed = report.outcomes[1] as CanonicalObservationWriteOutcome.PersistenceUncertain
        assertEquals(1, failed.index)
        assertEquals("insert_provenance", failed.causeOperation)
        assertTrue("later insert was never started and is confirmed rolled back",
            report.outcomes[2] is CanonicalObservationWriteOutcome.RolledBack)
        assertEquals(3, report.submittedRecordCount)
        assertEquals(3, report.recordOutcomeCount)
        assertEquals(0, report.persistedCount)
        assertEquals(0, report.recordStorageFailureCount)
        assertEquals(1, report.confirmedNotPersistedCount)
        assertEquals(2, report.persistenceUncertainCount)
        assertEquals(3, report.uncommittedRecordCount)
        assertEquals(0, report.unaccountedRecordCount)
    }

    @Test fun transactionLevelCommitFailureAddsTechnicalFailureAndKeepsAllRecordsUncertain() {
        val plan = CanonicalObservationWriteContract.classify(listOf(record("a"), record("b")))
        val report = CanonicalObservationWriteContract.uncertainReport(
            plan, "commit_failure", failedIndex = null, failedOperation = "commit",
        )
        val technical = report.technicalFailures.single()
        assertEquals(CanonicalWriteFailureCategory.TRANSACTION, technical.category)
        assertEquals("commit", technical.operation)
        assertNull(technical.record)
        assertNull(technical.index)
        assertEquals(2, report.persistenceUncertainCount)
        assertEquals(0, report.confirmedNotPersistedCount)
        assertEquals(2, report.uncommittedRecordCount)
        report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.PersistenceUncertain>()
            .forEach { assertEquals("commit", it.causeOperation) }
        assertEquals(0, report.unaccountedRecordCount)
    }

    @Test fun knownTechnicalOperationsWinEvenWhenAnIndexWasCarried() {
        val commit = CanonicalObservationWriteOutcome.StorageFailure(1, "commit")
        val rollback = CanonicalObservationWriteOutcome.StorageFailure(0, "rollback_failure")
        val begin = CanonicalObservationWriteOutcome.StorageFailure(0, "begin_transaction")
        val helper = CanonicalObservationWriteOutcome.StorageFailure(0, "helper_close_failure")
        val closed = CanonicalObservationWriteOutcome.StorageFailure(0, "closed")
        val unknownTechnical = CanonicalObservationWriteOutcome.StorageFailure(null, "mystery_operation")
        assertEquals(CanonicalWriteFailureCategory.TRANSACTION, commit.category)
        assertEquals(CanonicalWriteFailureCategory.TRANSACTION, rollback.category)
        assertEquals(CanonicalWriteFailureCategory.TRANSACTION, begin.category)
        assertEquals(CanonicalWriteFailureCategory.HELPER_LIFECYCLE, helper.category)
        assertEquals(CanonicalWriteFailureCategory.HELPER_LIFECYCLE, closed.category)
        assertEquals(CanonicalWriteFailureCategory.OTHER_TECHNICAL, unknownTechnical.category)
        assertTrue("record-bound insert failure keeps RECORD_OPERATION",
            CanonicalObservationWriteOutcome.StorageFailure(0, "insert", record("a")).category ==
                CanonicalWriteFailureCategory.RECORD_OPERATION)
    }

    @Test fun rolledBackReportStillConfirmsOnlyTheFailedRecordAndRollsBackTheRest() {
        val plan = CanonicalObservationWriteContract.classify(listOf(record("a"), record("b"), record("c")))
        val report = CanonicalObservationWriteContract.rolledBackReport(
            plan, "storage_failure", failedIndex = 1, failedOperation = "insert_provenance",
        )
        assertTrue(report.outcomes[0] is CanonicalObservationWriteOutcome.RolledBack)
        val failed = report.outcomes[1] as CanonicalObservationWriteOutcome.StorageFailure
        assertEquals(1, failed.index)
        assertEquals("insert_provenance", failed.operation)
        assertEquals(CanonicalWriteFailureCategory.RECORD_OPERATION, failed.category)
        assertEquals("b", failed.record?.sampleId)
        assertTrue(report.outcomes[2] is CanonicalObservationWriteOutcome.RolledBack)
        assertEquals(3, report.confirmedNotPersistedCount)
        assertEquals(0, report.persistenceUncertainCount)
        assertEquals(0, report.unaccountedRecordCount)
    }
}

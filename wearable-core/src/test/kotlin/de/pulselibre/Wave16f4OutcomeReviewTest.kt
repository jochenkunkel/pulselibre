package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Welle 16F.4 Q8.4 review test: pins the current outcome-report partition/composition behavior for the 16G review
 * notes. Pure contract code only; no production behavior change.
 */
class Wave16f4OutcomeReviewTest {
    private fun record(sample: String, at: Long = 1_000L) = CanonicalObservationRecord(
        deviceId = "review-device", metric = "heart_rate", measuredAtEpochMillis = at,
        value = 72.0, unit = "bpm", sampleId = sample, receivedAtEpochMillis = at + 10L,
    )

    @Test fun unaccountedRecordCountIsComputedButNotEnforcedByReportConstructor() {
        val r1 = record("r1")
        val report = CanonicalObservationWriteReport(
            outcomes = listOf(CanonicalObservationWriteOutcome.Inserted(r1)),
            submittedRecordCount = 2,
        )
        assertEquals(2, report.submittedRecordCount)
        assertEquals(1, report.accountedOutcomeRecordCount)
        assertEquals(1, report.unaccountedRecordCount)
        // Also no enforcement when unaccounted is negative (over-accounting by construction).
        val over = CanonicalObservationWriteReport(
            outcomes = listOf(
                CanonicalObservationWriteOutcome.Inserted(r1),
                CanonicalObservationWriteOutcome.Inserted(record("r2")),
            ),
            submittedRecordCount = 1,
        )
        assertEquals(-1, over.unaccountedRecordCount)
    }

    @Test fun contractProducersKeepPartitionCompleteForClassifyRolledBackAndUncertain() {
        val r1 = record("r1")
        val r2 = record("r2")
        val classified = CanonicalObservationWriteContract.classify(listOf(r1, r2))
        assertEquals(0, classified.unaccountedRecordCount)
        assertEquals(2, classified.recordOutcomeCount)
        assertEquals(2, classified.persistedCount)

        val rolled = CanonicalObservationWriteContract.rolledBackReport(
            classified, "storage_failure", failedIndex = 1, failedOperation = "insert",
        )
        assertEquals(0, rolled.unaccountedRecordCount)
        assertEquals(2, rolled.recordOutcomeCount)
        assertEquals(1, rolled.recordStorageFailureCount)
        assertTrue(rolled.outcomes[1] is CanonicalObservationWriteOutcome.StorageFailure)
        assertEquals(CanonicalWriteFailureCategory.RECORD_OPERATION,
            (rolled.outcomes[1] as CanonicalObservationWriteOutcome.StorageFailure).category)

        val uncertain = CanonicalObservationWriteContract.uncertainReport(
            classified, "commit_failure", failedOperation = "commit",
        )
        assertEquals(0, uncertain.unaccountedRecordCount)
        assertEquals(2, uncertain.persistenceUncertainCount)
        assertEquals(2, uncertain.recordOutcomeCount)
        assertEquals(2, uncertain.outcomes.count { it is CanonicalObservationWriteOutcome.PersistenceUncertain })
        assertEquals(1, uncertain.technicalFailures.size)
        assertEquals("commit", uncertain.technicalFailures.single().operation)
        assertEquals(CanonicalWriteFailureCategory.TRANSACTION, uncertain.technicalFailures.single().category)
        assertNull(uncertain.technicalFailures.single().record)
        assertEquals(1, uncertain.transactionFailureCount)
        assertFalse(uncertain.committed)
        assertEquals(0, uncertain.persistedCount)
    }

    @Test
    fun uncertainRollbackWithIndexedFailureClassifiesOnlyThatRowAsConfirmedNotPersistedStorageFailure() {
        val plan = CanonicalObservationWriteContract.classify(listOf(record("r1"), record("r2")))
        val uncertain = CanonicalObservationWriteContract.uncertainReport(
            plan, "rollback_failure", failedIndex = 1, failedOperation = "insert_provenance",
        )
        // Current behavior: the indexed failed record becomes StorageFailure(RECORD_OPERATION), counted as confirmed
        // not persisted; only the other planned insert becomes PersistenceUncertain.
        val failed = uncertain.outcomes[1]
        assertTrue(failed is CanonicalObservationWriteOutcome.StorageFailure)
        failed as CanonicalObservationWriteOutcome.StorageFailure
        assertEquals(1, failed.index)
        assertEquals("insert_provenance", failed.operation)
        assertEquals(CanonicalWriteFailureCategory.RECORD_OPERATION, failed.category)
        assertEquals("r2", failed.record?.sampleId)
        assertTrue(uncertain.outcomes[0] is CanonicalObservationWriteOutcome.PersistenceUncertain)
        assertEquals(1, uncertain.recordStorageFailureCount)
        assertEquals(1, uncertain.confirmedNotPersistedCount)
        assertEquals(1, uncertain.persistenceUncertainCount)
        assertEquals(2, uncertain.uncommittedRecordCount)
        assertEquals(0, uncertain.unaccountedRecordCount)
    }

    @Test
    fun unknownOperationRemainsOtherTechnicalAndNeverCountsAsRecord() {
        val plan = CanonicalObservationWriteContract.classify(listOf(record("r1")))
        val report = CanonicalObservationWriteContract.rolledBackReport(
            plan, "storage_failure", failedOperation = "mystery_op",
        )
        val technical = report.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>()
            .single { it.index == null }
        assertEquals(CanonicalWriteFailureCategory.OTHER_TECHNICAL, technical.category)
        assertNull(technical.record)
        assertEquals(1, report.recordOutcomeCount)
        assertEquals(0, report.unaccountedRecordCount)
    }
}

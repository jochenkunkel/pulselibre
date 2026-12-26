package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Welle 16H.1 Q2 (P3-16G-6): contradiction-free outcome partition validation for planning and result reports.
 * The constructor stays source-compatible (no breaking API/copy clamping); invalid reports are detected explicitly
 * and rejected fail-closed by production consumers.
 */
class Wave16h1PartitionContractTest {
    private fun record(sample: String, at: Long = 1_000L, value: Double = 72.0) = CanonicalObservationRecord(
        deviceId = "w16h1-partition-device", metric = "heart_rate", measuredAtEpochMillis = at,
        value = value, unit = "bpm", sampleId = sample, receivedAtEpochMillis = at + 100L,
    )

    private fun assertConsistentResult(report: CanonicalObservationWriteReport, submitted: Int) {
        assertTrue("complete record partition", report.hasCompleteRecordPartition)
        assertTrue("consistent result partition", report.hasConsistentResultPartition)
        assertEquals(submitted, report.submittedRecordCount)
        assertEquals(submitted, report.recordOutcomeCount)
        assertEquals(submitted, report.accountedOutcomeRecordCount)
        assertEquals(0, report.unaccountedRecordCount)
        assertEquals(
            report.submittedRecordCount,
            report.persistedCount + report.identicalDuplicateCount +
                report.confirmedNotPersistedCount + report.persistenceUncertainCount,
        )
    }

    @Test fun planningClassificationIsCompleteButMixedPlansAreNotCompletedResults() {
        val plan = CanonicalObservationWriteContract.classify(listOf(
            record("new"), record("existing", value = 73.0), record("invalid", value = Double.NaN),
        ), existing = listOf(record("existing")))
        assertTrue("record accounting is complete even for a plan", plan.hasCompleteRecordPartition)
        assertFalse("classification plan must not be mistaken for a completed mixed result",
            plan.hasConsistentResultPartition)
        assertEquals(3, plan.submittedRecordCount)
        assertEquals(3, plan.recordOutcomeCount)
        assertEquals(0, plan.unaccountedRecordCount)

        val result = CanonicalObservationWriteContract.rolledBackReport(plan, "invalid_or_conflict")
        assertConsistentResult(result, 3)
        assertEquals(0, result.persistedCount)
        assertEquals(3, result.confirmedNotPersistedCount)
        assertEquals(0, result.persistenceUncertainCount)
    }

    @Test fun successAndIdenticalDuplicatesAreConsistentCompletedResults() {
        val plan = CanonicalObservationWriteContract.classify(listOf(record("a"), record("a"), record("b")))
        assertConsistentResult(plan, 3)
        assertEquals(2, plan.persistedCount)
        assertEquals(1, plan.identicalDuplicateCount)

        val duplicatesOnly = CanonicalObservationWriteContract.classify(
            listOf(record("existing")), existing = listOf(record("existing")),
        )
        assertConsistentResult(duplicatesOnly, 1)
        assertEquals(0, duplicatesOnly.persistedCount)
        assertEquals(1, duplicatesOnly.identicalDuplicateCount)
        assertFalse(duplicatesOnly.wouldRequireRollback)
    }

    @Test fun rolledBackUncertainAndTechnicalFailuresKeepExactPartition() {
        val plan = CanonicalObservationWriteContract.classify(listOf(
            record("a"), record("b"), record("c"),
        ))
        val rolledBack = CanonicalObservationWriteContract.rolledBackReport(
            plan, "storage_failure", failedIndex = 1, failedOperation = "insert",
        )
        assertConsistentResult(rolledBack, 3)
        assertEquals(1, rolledBack.recordStorageFailureCount)
        assertEquals(2, rolledBack.rolledBackCount)
        assertEquals(3, rolledBack.confirmedNotPersistedCount)

        val uncertain = CanonicalObservationWriteContract.uncertainReport(
            plan, "rollback_failure", failedIndex = 1, failedOperation = "insert_provenance",
            firstUnattemptedIndex = 2,
        )
        assertConsistentResult(uncertain, 3)
        assertEquals(2, uncertain.persistenceUncertainCount)
        assertEquals(1, uncertain.confirmedNotPersistedCount)
        assertEquals(3, uncertain.uncommittedRecordCount)

        val commitUncertain = CanonicalObservationWriteContract.uncertainReport(
            plan, "commit_failure", failedIndex = null, failedOperation = "commit",
        )
        val withTechnical = commitUncertain.copy(outcomes = commitUncertain.outcomes +
            CanonicalObservationWriteOutcome.StorageFailure(null, "rollback_failure", category = CanonicalWriteFailureCategory.TRANSACTION) +
            CanonicalObservationWriteOutcome.StorageFailure(null, "helper_close_failure", category = CanonicalWriteFailureCategory.HELPER_LIFECYCLE))
        assertConsistentResult(withTechnical, 3)
        assertEquals(3, withTechnical.persistenceUncertainCount)
        assertEquals(3, withTechnical.technicalFailures.size)
        assertEquals(listOf("commit", "rollback_failure", "helper_close_failure"),
            withTechnical.technicalFailures.map { it.operation })
        assertTrue(withTechnical.technicalFailures.all { it.record == null })
    }

    @Test fun invalidConstructedAndCopiedPartitionsAreDetectedWithoutSilentClamping() {
        val r1 = record("r1")
        val r2 = record("r2", 2_000L)

        val incomplete = CanonicalObservationWriteReport(
            outcomes = listOf(CanonicalObservationWriteOutcome.Inserted(r1)),
            submittedRecordCount = 2,
        )
        assertFalse(incomplete.hasCompleteRecordPartition)
        assertFalse(incomplete.hasConsistentResultPartition)
        assertEquals(1, incomplete.unaccountedRecordCount)

        val overAccounted = CanonicalObservationWriteReport(
            outcomes = listOf(CanonicalObservationWriteOutcome.Inserted(r1), CanonicalObservationWriteOutcome.Inserted(r2)),
            submittedRecordCount = 1,
        )
        assertFalse(overAccounted.hasCompleteRecordPartition)
        assertFalse(overAccounted.hasConsistentResultPartition)
        assertEquals(-1, overAccounted.unaccountedRecordCount)

        val recordlessRecordFailure = CanonicalObservationWriteReport(
            outcomes = listOf(
                CanonicalObservationWriteOutcome.Inserted(r1),
                CanonicalObservationWriteOutcome.StorageFailure(0, "insert"),
            ),
            submittedRecordCount = 2,
            committed = false,
        )
        assertFalse("recordless StorageFailure must not count as a record",
            recordlessRecordFailure.hasCompleteRecordPartition)
        assertEquals(0, recordlessRecordFailure.recordStorageFailureCount)

        val technicalWithRecord = CanonicalObservationWriteReport(
            outcomes = listOf(
                CanonicalObservationWriteOutcome.Inserted(r1),
                CanonicalObservationWriteOutcome.StorageFailure(
                    null, "commit", record = r2, category = CanonicalWriteFailureCategory.TRANSACTION,
                ),
            ),
            submittedRecordCount = 2,
            committed = false,
        )
        assertFalse("technical failure carrying a record is invalid",
            technicalWithRecord.hasCompleteRecordPartition)

        val plannedInsertAsConfirmed = CanonicalObservationWriteReport(
            outcomes = listOf(CanonicalObservationWriteOutcome.Inserted(r1)),
            committed = false, submittedRecordCount = 1,
        )
        assertTrue(plannedInsertAsConfirmed.hasCompleteRecordPartition)
        assertFalse("non-committed result must not present planned insert as confirmed",
            plannedInsertAsConfirmed.hasConsistentResultPartition)

        val committedWithUncertainty = CanonicalObservationWriteReport(
            outcomes = listOf(
                CanonicalObservationWriteOutcome.IdenticalDuplicate(r1, r1),
                CanonicalObservationWriteOutcome.PersistenceUncertain(1, r2, "rollback_failure"),
            ),
            committed = true, submittedRecordCount = 2,
        )
        assertTrue(committedWithUncertainty.hasCompleteRecordPartition)
        assertFalse("committed result must not carry rollback-requiring outcomes",
            committedWithUncertainty.hasConsistentResultPartition)

        val valid = CanonicalObservationWriteContract.rolledBackReport(
            CanonicalObservationWriteContract.classify(listOf(r1, r2)), "cancelled", cancelled = true,
        )
        assertConsistentResult(valid, 2)
        val copiedMissing = valid.copy(outcomes = valid.outcomes.dropLast(1))
        assertFalse(copiedMissing.hasCompleteRecordPartition)
        assertFalse(copiedMissing.hasConsistentResultPartition)
        val copiedExtra = valid.copy(outcomes = valid.outcomes + CanonicalObservationWriteOutcome.RolledBack(2, r1, "extra"))
        assertFalse(copiedExtra.hasCompleteRecordPartition)
        assertFalse(copiedExtra.hasConsistentResultPartition)
        val copiedCommittedInsert = CanonicalObservationWriteReport(
            outcomes = listOf(CanonicalObservationWriteOutcome.Inserted(r1)),
            committed = true, submittedRecordCount = 1,
        ).copy(committed = false)
        assertFalse(copiedCommittedInsert.hasConsistentResultPartition)
        assertEquals(0, copiedCommittedInsert.persistedCount)
    }

    @Test fun defaultSubmittedCountUsesOnlyRecordBearingOutcomesAndTechnicalFailureStaysSeparate() {
        val r1 = record("r1")
        val report = CanonicalObservationWriteReport(
            outcomes = listOf(
                CanonicalObservationWriteOutcome.RolledBack(0, r1, "cancelled"),
                CanonicalObservationWriteOutcome.StorageFailure(null, "commit"),
            ),
            committed = false,
        )
        assertConsistentResult(report, 1)
        assertEquals(1, report.recordOutcomeCount)
        assertEquals(1, report.persistedCount + report.identicalDuplicateCount +
            report.confirmedNotPersistedCount + report.persistenceUncertainCount)
        assertEquals(1, report.technicalFailures.size)
        assertEquals("commit", report.technicalFailures.single().operation)
        assertTrue(report.technicalFailures.single().record == null)
    }
}

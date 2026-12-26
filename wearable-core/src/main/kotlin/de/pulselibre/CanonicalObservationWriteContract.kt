package de.pulselibre

/** Fields that can differ inside the existing canonical primary key identity. */
enum class CanonicalConflictField { VALUE, UNIT, RECEIVED_AT, PROVENANCE }

/**
 * Typed classification of [CanonicalObservationWriteOutcome.StorageFailure]: record-bound operation failure versus
 * transaction or helper/lifecycle technical failure. Technical failures never count as input records.
 */
enum class CanonicalWriteFailureCategory { RECORD_OPERATION, TRANSACTION, HELPER_LIFECYCLE, OTHER_TECHNICAL }

private val transactionFailureOperations = setOf(
    "commit", "commit_failure", "rollback", "rollback_failure", "begin_transaction",
    "open_or_migrate", "storage_failure",
)
private val helperLifecycleFailureOperations = setOf("helper_close_failure", "closed")

/**
 * Fixed, documented operation-to-category classification (no substring guessing; unknown operations stay OTHER).
 * Known transaction/helper operations win over the index-only fallback even when an index was carried along, so a
 * technical failure can never be mislabeled as a record-bound failure.
 */
internal fun defaultStorageFailureCategory(index: Int?, operation: String): CanonicalWriteFailureCategory = when {
    operation in transactionFailureOperations -> CanonicalWriteFailureCategory.TRANSACTION
    operation in helperLifecycleFailureOperations -> CanonicalWriteFailureCategory.HELPER_LIFECYCLE
    index != null -> CanonicalWriteFailureCategory.RECORD_OPERATION
    else -> CanonicalWriteFailureCategory.OTHER_TECHNICAL
}

/**
 * Per-observation write outcome for the canonical store. A row is only [Inserted] when the history commit actually
 * succeeded; an atomic history import converts planned inserts to [RolledBack] whenever it commits nothing.
 *
 * Extended outcome contract (Welle 16F.3 Q5): outcomes with a non-null [record] represent submitted records one-to-one
 * (all per-record outcomes carry their input record, including record-bound [StorageFailure] entries). Outcomes with
 * [StorageFailure.index] == null are technical transaction/helper/lifecycle failures, typed by [StorageFailure.category],
 * and are never counted as input records.
 */
sealed interface CanonicalObservationWriteOutcome {
    val record: CanonicalObservationRecord?

    data class Inserted(override val record: CanonicalObservationRecord) : CanonicalObservationWriteOutcome
    data class IdenticalDuplicate(
        override val record: CanonicalObservationRecord,
        val existing: CanonicalObservationRecord,
    ) : CanonicalObservationWriteOutcome
    data class IdentityConflict(
        override val record: CanonicalObservationRecord,
        val existing: CanonicalObservationRecord,
        val differingFields: Set<CanonicalConflictField>,
    ) : CanonicalObservationWriteOutcome
    data class Invalid(
        val index: Int,
        override val record: CanonicalObservationRecord?,
        val reason: String,
    ) : CanonicalObservationWriteOutcome

    /**
     * A storage failure. With [index] != null and [record] set it is a confirmed non-persisted submitted record
     * ([CanonicalWriteFailureCategory.RECORD_OPERATION]); with `index == null` it is a technical transaction or
     * helper/lifecycle failure and carries no record. Technical failures remain fully visible in [outcomes] and in the
     * typed report views.
     */
    data class StorageFailure(
        val index: Int?,
        val operation: String,
        override val record: CanonicalObservationRecord? = null,
        val category: CanonicalWriteFailureCategory = defaultStorageFailureCategory(index, operation),
    ) : CanonicalObservationWriteOutcome

    /** A planned insert that was not persisted because the atomic history import rolled back. */
    data class RolledBack(
        val index: Int,
        override val record: CanonicalObservationRecord?,
        val reason: String,
    ) : CanonicalObservationWriteOutcome

    /**
     * A planned insert whose persistence could not be verified after a failed COMMIT/rollback cleanup. This outcome
     * deliberately claims neither persistence nor rollback; callers must not treat it as persisted, duplicate or
     * confirmed non-persisted data loss. [causeOperation] retains the primary failed operation whose handling led to
     * the uncertain transaction state when there is one (for example `insert_provenance` or `commit`); it is
     * informational only and never turns this record into a record-bound [StorageFailure].
     */
    data class PersistenceUncertain(
        val index: Int,
        override val record: CanonicalObservationRecord?,
        val reason: String,
        val causeOperation: String? = null,
    ) : CanonicalObservationWriteOutcome
}

private fun defaultSubmittedRecordCount(outcomes: List<CanonicalObservationWriteOutcome>): Int =
    outcomes.count { it.record != null }

/**
 * Batch summary with an explicit input-record contract and typed technical failures.
 *
 * - [submittedRecordCount] is the explicit number of input records submitted for this report. Contract producers pass
 *   the original input size (also across rolled-back/uncertain transformations); technical failures never increase it.
 * - Per-record partition: submitted records = [persistedCount] + [identicalDuplicateCount] +
 *   [confirmedNotPersistedCount] + [persistenceUncertainCount]. [unaccountedRecordCount] must be zero for
 *   contract-consistent reports; [hasCompleteRecordPartition] and [hasConsistentResultPartition] expose this check
 *   without throwing or silently clamping.
 * - [classify] returns a pure planning report (hypothetical commit if later executed without failures); only a report
 *   returned by the write port (`appendAtomic`) is persistence evidence. Result consumers must reject reports whose
 *   [hasConsistentResultPartition] is false.
 * - [uncommittedRecordCount] is the count used by diagnostics for non-confirmed submitted records (confirmed
 *   not-persisted plus persistence-uncertain records; identical duplicates are already-confirmed existing data).
 * - [transactionFailures] / [helperLifecycleFailures] / [otherTechnicalFailures] are typed technical failure views and
 *   are never counted as submitted records.
 * - [committed] distinguishes an actual SQLite commit; [persistedCount] is zero whenever nothing was committed, and
 *   [PersistenceUncertain][CanonicalObservationWriteOutcome.PersistenceUncertain] is never presented as rollback,
 *   confirmed data loss or a successful commit.
 */
data class CanonicalObservationWriteReport(
    val outcomes: List<CanonicalObservationWriteOutcome>,
    val committed: Boolean = true,
    val cancelled: Boolean = false,
    val submittedRecordCount: Int = defaultSubmittedRecordCount(outcomes),
) {
    init {
        require(submittedRecordCount >= 0) { "submittedRecordCount must be non-negative" }
    }

    val recordOutcomes: List<CanonicalObservationWriteOutcome> get() = outcomes.filter { it.record != null }
    val recordOutcomeCount: Int get() = recordOutcomes.size
    val insertedCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.Inserted }
    val identicalDuplicateCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.IdenticalDuplicate }
    val conflictCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.IdentityConflict }
    val invalidCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.Invalid }
    val storageFailureCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.StorageFailure }
    val recordStorageFailureCount: Int get() = outcomes.count {
        it is CanonicalObservationWriteOutcome.StorageFailure &&
            it.record != null &&
            it.category == CanonicalWriteFailureCategory.RECORD_OPERATION
    }
    val rolledBackCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.RolledBack }
    val persistenceUncertainCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.PersistenceUncertain }
    val technicalFailures: List<CanonicalObservationWriteOutcome.StorageFailure>
        get() = outcomes.filterIsInstance<CanonicalObservationWriteOutcome.StorageFailure>().filter {
            it.category != CanonicalWriteFailureCategory.RECORD_OPERATION
        }
    val transactionFailures: List<CanonicalObservationWriteOutcome.StorageFailure>
        get() = technicalFailures.filter { it.category == CanonicalWriteFailureCategory.TRANSACTION }
    val helperLifecycleFailures: List<CanonicalObservationWriteOutcome.StorageFailure>
        get() = technicalFailures.filter { it.category == CanonicalWriteFailureCategory.HELPER_LIFECYCLE }
    val otherTechnicalFailures: List<CanonicalObservationWriteOutcome.StorageFailure>
        get() = technicalFailures.filter { it.category == CanonicalWriteFailureCategory.OTHER_TECHNICAL }
    val transactionFailureCount: Int get() = transactionFailures.size
    val helperLifecycleFailureCount: Int get() = helperLifecycleFailures.size
    val wouldRequireRollback: Boolean get() = !committed || cancelled || outcomes.any {
        it is CanonicalObservationWriteOutcome.IdentityConflict ||
            it is CanonicalObservationWriteOutcome.Invalid ||
            it is CanonicalObservationWriteOutcome.StorageFailure ||
            it is CanonicalObservationWriteOutcome.RolledBack ||
            it is CanonicalObservationWriteOutcome.PersistenceUncertain
    }
    /** Count actually committed as new rows; never counts rolled-back or merely planned inserts. */
    val persistedCount: Int get() = if (committed && !wouldRequireRollback) insertedCount else 0
    /** Submitted records confirmed not persisted by this transaction (conflict/invalid/rollback/record failure). */
    val confirmedNotPersistedCount: Int
        get() = conflictCount + invalidCount + rolledBackCount + recordStorageFailureCount
    /** Diagnostics amount for `history_uncommitted_records` (excludes already-confirmed identical duplicates). */
    val uncommittedRecordCount: Int get() = confirmedNotPersistedCount + persistenceUncertainCount
    /**
     * Per-record outcomes partition (each submitted record maps to exactly one): inserted/planned inserts,
     * identical duplicates, identity conflicts, invalid, rolled back, record-bound storage failures and uncertain.
     */
    val accountedOutcomeRecordCount: Int
        get() = insertedCount + identicalDuplicateCount + conflictCount + invalidCount +
            rolledBackCount + recordStorageFailureCount + persistenceUncertainCount

    /** Submitted records not accounted for by any per-record outcome category (must be zero for contract reports). */
    val unaccountedRecordCount: Int get() = submittedRecordCount - accountedOutcomeRecordCount

    /**
     * Complete record partition independent of `committed`: every submitted record has exactly one record-bound
     * outcome, technical failures carry no record and are never counted as records, and no negative/missing/extra
     * count is clamped. True for valid planning and result reports.
     */
    val hasCompleteRecordPartition: Boolean
        get() = submittedRecordCount >= 0 &&
            recordOutcomeCount == submittedRecordCount &&
            accountedOutcomeRecordCount == submittedRecordCount &&
            unaccountedRecordCount == 0 &&
            outcomes.none { outcome ->
                outcome is CanonicalObservationWriteOutcome.StorageFailure &&
                    ((outcome.record == null) ==
                        (outcome.category == CanonicalWriteFailureCategory.RECORD_OPERATION))
            }

    /**
     * Contradiction-free completed/result partition:
     * `submittedRecordCount == persistedCount + identicalDuplicateCount + confirmedNotPersistedCount +
     * persistenceUncertainCount`; a committed report carries neither cancellation nor rollback-requiring outcomes,
     * and a non-committed report never presents planned [Inserted] inserts as confirmed. Production result consumers
     * fail closed when this is false.
     */
    val hasConsistentResultPartition: Boolean
        get() = hasCompleteRecordPartition &&
            submittedRecordCount == persistedCount + identicalDuplicateCount +
                confirmedNotPersistedCount + persistenceUncertainCount &&
            (!committed || !wouldRequireRollback) &&
            (committed || insertedCount == 0)
}

/** Compact allocation-light identity key used by batch planning; exact same four PK columns as the canonical table. */
internal data class CanonicalObservationIdentity(
    val deviceId: String,
    val metric: String,
    val measuredAtEpochMillis: Long,
    val sampleId: String,
)

internal fun CanonicalObservationRecord.identity(): CanonicalObservationIdentity =
    CanonicalObservationIdentity(deviceId, metric, measuredAtEpochMillis, sampleId)

/** Pure classification contract for owner approval S1; it performs no I/O and defines no additional identity rule. */
object CanonicalObservationWriteContract {
    fun identityKey(record: CanonicalObservationRecord): String =
        "${record.deviceId}\u0000${record.metric}\u0000${record.measuredAtEpochMillis}\u0000${record.sampleId}"

    fun invalidReason(record: CanonicalObservationRecord, requireSampleId: Boolean = false): String? = when {
        record.deviceId.isBlank() -> "blank deviceId"
        record.metric.isBlank() -> "blank metric"
        record.unit.isBlank() -> "blank unit"
        record.measuredAtEpochMillis < 0L -> "negative measured time"
        !record.value.isFinite() -> "non-finite value"
        record.receivedAtEpochMillis != null && record.receivedAtEpochMillis < 0L -> "negative received time"
        requireSampleId && record.sampleId.isBlank() -> "missing sample ID"
        else -> null
    }

    /**
     * Classifies records against the current store rows and against earlier records of the same batch.
     * Existing/earlier row wins for identity comparison (no silent overwrite); exact same value bits, unit and
     * receivedAt become IdenticalDuplicate, any differing field becomes IdentityConflict. Missing sample IDs keep
     * the existing blank-key semantics unless [requireSampleId] is enabled as an explicit owner policy.
     */
    fun classify(
        records: List<CanonicalObservationRecord>,
        existing: List<CanonicalObservationRecord> = emptyList(),
        requireSampleId: Boolean = false,
    ): CanonicalObservationWriteReport {
        val expected = existing.size + records.size
        val mapCapacity = ((expected.toLong() * 4L / 3L) + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val firstByIdentity = HashMap<CanonicalObservationIdentity, CanonicalObservationRecord>(mapCapacity)
        for (row in existing) {
            if (invalidReason(row, requireSampleId = false) == null) {
                firstByIdentity.putIfAbsent(row.identity(), row)
            }
        }
        val outcomes = ArrayList<CanonicalObservationWriteOutcome>(records.size)
        for ((index, record) in records.withIndex()) {
            val invalid = invalidReason(record, requireSampleId)
            if (invalid != null) {
                outcomes += CanonicalObservationWriteOutcome.Invalid(index, record, invalid)
                continue
            }
            val key = record.identity()
            val first = firstByIdentity[key]
            if (first == null) {
                firstByIdentity[key] = record
                outcomes += CanonicalObservationWriteOutcome.Inserted(record)
            } else {
                var fields: MutableSet<CanonicalConflictField>? = null
                if (record.value.toBits() != first.value.toBits()) {
                    fields = linkedSetOf(CanonicalConflictField.VALUE)
                }
                if (record.unit != first.unit) {
                    if (fields == null) fields = linkedSetOf()
                    fields += CanonicalConflictField.UNIT
                }
                if (record.receivedAtEpochMillis != first.receivedAtEpochMillis) {
                    if (fields == null) fields = linkedSetOf()
                    fields += CanonicalConflictField.RECEIVED_AT
                }
                if (record.provenance != first.provenance) {
                    if (fields == null) fields = linkedSetOf()
                    fields += CanonicalConflictField.PROVENANCE
                }
                outcomes += if (fields == null) {
                    CanonicalObservationWriteOutcome.IdenticalDuplicate(record, first)
                } else {
                    CanonicalObservationWriteOutcome.IdentityConflict(record, first, fields)
                }
            }
        }
        return CanonicalObservationWriteReport(outcomes, submittedRecordCount = records.size)
    }

    /** Converts a failed atomic import plan to a non-committed report that never exposes rolled-back rows as Inserted. */
    fun rolledBackReport(
        plan: CanonicalObservationWriteReport,
        reason: String,
        cancelled: Boolean = false,
        failedIndex: Int? = null,
        failedOperation: String? = null,
    ): CanonicalObservationWriteReport {
        val outcomes = plan.outcomes.mapIndexedNotNull { index, outcome ->
            when {
                outcome is CanonicalObservationWriteOutcome.Inserted &&
                    failedIndex == index && failedOperation != null ->
                    CanonicalObservationWriteOutcome.StorageFailure(
                        index, failedOperation, record = outcome.record,
                        category = CanonicalWriteFailureCategory.RECORD_OPERATION,
                    )
                outcome is CanonicalObservationWriteOutcome.Inserted ->
                    CanonicalObservationWriteOutcome.RolledBack(index, outcome.record, reason)
                else -> outcome
            }
        }.toMutableList()
        if (failedOperation != null && failedIndex == null) {
            outcomes += CanonicalObservationWriteOutcome.StorageFailure(null, failedOperation)
        }
        return CanonicalObservationWriteReport(
            outcomes, committed = false, cancelled = cancelled,
            submittedRecordCount = plan.submittedRecordCount,
        )
    }

    /**
     * Converts a failed commit/rollback whose final SQLite state could not be verified into an honest report:
     * every attempted planned insert becomes [CanonicalObservationWriteOutcome.PersistenceUncertain] and is never
     * classified as confirmed non-persisted ([RolledBack] or record-bound [StorageFailure]) because a failed rollback
     * may have left the observation row (for example after a successful observation insert followed by a failed
     * provenance insert) in an unknown state. Planned inserts after [firstUnattemptedIndex] were never started and
     * stay confirmed [RolledBack]; already-confirmed identical duplicates/conflicts/invalid outcomes are unchanged.
     *
     * [failedIndex]/[failedOperation] retain the primary record-operation failure on the affected
     * [PersistenceUncertain.causeOperation] or, for a transaction-level failure without a record index, as a separate
     * technical [StorageFailure] (never counted as a record).
     */
    fun uncertainReport(
        plan: CanonicalObservationWriteReport,
        reason: String,
        failedIndex: Int? = null,
        failedOperation: String? = null,
        firstUnattemptedIndex: Int? = failedIndex?.plus(1),
    ): CanonicalObservationWriteReport {
        val outcomes = plan.outcomes.mapIndexedNotNull { index, outcome ->
            when {
                outcome is CanonicalObservationWriteOutcome.Inserted &&
                    firstUnattemptedIndex != null && index >= firstUnattemptedIndex ->
                    CanonicalObservationWriteOutcome.RolledBack(index, outcome.record, reason)
                outcome is CanonicalObservationWriteOutcome.Inserted ->
                    CanonicalObservationWriteOutcome.PersistenceUncertain(
                        index, outcome.record, reason,
                        causeOperation = when {
                            failedIndex == null -> failedOperation
                            index == failedIndex -> failedOperation
                            else -> null
                        },
                    )
                else -> outcome
            }
        }.toMutableList()
        if (failedOperation != null && failedIndex == null) {
            outcomes += CanonicalObservationWriteOutcome.StorageFailure(null, failedOperation)
        }
        return CanonicalObservationWriteReport(
            outcomes, committed = false, cancelled = false,
            submittedRecordCount = plan.submittedRecordCount,
        )
    }
}

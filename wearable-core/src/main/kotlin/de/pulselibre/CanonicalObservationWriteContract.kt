package de.pulselibre

/** Fields that can differ inside the existing canonical primary key identity. */
enum class CanonicalConflictField { VALUE, UNIT, RECEIVED_AT, PROVENANCE }

/**
 * Per-observation write outcome for the canonical store. A row is only [Inserted] when the history commit actually
 * succeeded; an atomic history import converts planned inserts to [RolledBack] whenever it commits nothing.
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
    data class StorageFailure(
        val index: Int?,
        val operation: String,
    ) : CanonicalObservationWriteOutcome {
        override val record: CanonicalObservationRecord? = null
    }
    /** A planned insert that was not persisted because the atomic history import rolled back. */
    data class RolledBack(
        val index: Int,
        override val record: CanonicalObservationRecord?,
        val reason: String,
    ) : CanonicalObservationWriteOutcome

    /**
     * A planned insert whose persistence could not be verified after a failed COMMIT/rollback cleanup. This outcome
     * deliberately claims neither persistence nor rollback; callers must not treat it as persisted or duplicate.
     */
    data class PersistenceUncertain(
        val index: Int,
        override val record: CanonicalObservationRecord?,
        val reason: String,
    ) : CanonicalObservationWriteOutcome
}

/**
 * Batch summary of per-record outcomes. [committed] distinguishes an actually committed SQLite transaction from a
 * rolled-back planning result; [persistedCount] is zero whenever nothing was committed.
 */
data class CanonicalObservationWriteReport(
    val outcomes: List<CanonicalObservationWriteOutcome>,
    val committed: Boolean = true,
    val cancelled: Boolean = false,
) {
    val insertedCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.Inserted }
    val identicalDuplicateCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.IdenticalDuplicate }
    val conflictCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.IdentityConflict }
    val invalidCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.Invalid }
    val storageFailureCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.StorageFailure }
    val rolledBackCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.RolledBack }
    val persistenceUncertainCount: Int get() = outcomes.count { it is CanonicalObservationWriteOutcome.PersistenceUncertain }
    val wouldRequireRollback: Boolean get() = !committed || cancelled || outcomes.any {
        it is CanonicalObservationWriteOutcome.IdentityConflict ||
            it is CanonicalObservationWriteOutcome.Invalid ||
            it is CanonicalObservationWriteOutcome.StorageFailure ||
            it is CanonicalObservationWriteOutcome.RolledBack ||
            it is CanonicalObservationWriteOutcome.PersistenceUncertain
    }
    /** Count actually committed as new rows; never counts rolled-back or merely planned inserts. */
    val persistedCount: Int get() = if (committed && !wouldRequireRollback) insertedCount else 0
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
        return CanonicalObservationWriteReport(outcomes)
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
                    CanonicalObservationWriteOutcome.StorageFailure(index, failedOperation)
                outcome is CanonicalObservationWriteOutcome.Inserted ->
                    CanonicalObservationWriteOutcome.RolledBack(index, outcome.record, reason)
                else -> outcome
            }
        }.toMutableList()
        if (failedOperation != null && failedIndex == null) {
            outcomes += CanonicalObservationWriteOutcome.StorageFailure(null, failedOperation)
        }
        return CanonicalObservationWriteReport(outcomes, committed = false, cancelled = cancelled)
    }

    /**
     * Converts a failed commit/rollback whose final SQLite state could not be verified into an honest report:
     * planned inserts become [CanonicalObservationWriteOutcome.PersistenceUncertain] (never RolledBack/Inserted).
     */
    fun uncertainReport(
        plan: CanonicalObservationWriteReport,
        reason: String,
        failedIndex: Int? = null,
        failedOperation: String? = null,
    ): CanonicalObservationWriteReport {
        val outcomes = plan.outcomes.mapIndexedNotNull { index, outcome ->
            when {
                outcome is CanonicalObservationWriteOutcome.Inserted &&
                    failedIndex == index && failedOperation != null ->
                    CanonicalObservationWriteOutcome.StorageFailure(index, failedOperation)
                outcome is CanonicalObservationWriteOutcome.Inserted ->
                    CanonicalObservationWriteOutcome.PersistenceUncertain(index, outcome.record, reason)
                else -> outcome
            }
        }.toMutableList()
        if (failedOperation != null && failedIndex == null) {
            outcomes += CanonicalObservationWriteOutcome.StorageFailure(null, failedOperation)
        }
        return CanonicalObservationWriteReport(outcomes, committed = false, cancelled = false)
    }
}

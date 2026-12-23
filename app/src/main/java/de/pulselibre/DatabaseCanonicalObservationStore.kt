package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteStatement

/**
 * Productive SQLite adapter for the separated canonical observation write contracts:
 * - [CanonicalObservationHistoryWritePort]: atomic history imports (all-or-nothing, typed outcomes, rollback on any
 *   invalid record, identity conflict, cancellation or storage/commit failure);
 * - [CanonicalObservationLiveWritePort]: one record per autocommit call, with the same duplicate/conflict distinction.
 *
 * Identity is the existing `observations` primary key `(device_id, metric, measured_at_ms, sample_id)`; no new
 * identity rule and no schema change are introduced here. The existing R1 recorder event path is untouched.
 */
internal class DatabaseCanonicalObservationStore(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
) : CanonicalObservationHistoryWritePort, CanonicalObservationLiveWritePort {
    override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
        CanonicalObservationWriteContract.invalidReason(observation)?.let {
            return CanonicalObservationWriteOutcome.Invalid(0, observation, it)
        }
        return try {
            helperFactory(context).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                val existing = findExisting(db, listOf(observation)).firstOrNull()
                val classified = CanonicalObservationWriteContract.classify(
                    listOf(observation),
                    listOfNotNull(existing),
                ).outcomes.single()
                if (classified !is CanonicalObservationWriteOutcome.Inserted) return@use classified
                val statement = db.compileStatement(
                    """INSERT INTO observations
                       (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                       VALUES(?, ?, ?, ?, ?, ?, ?)"""
                )
                try {
                    bindObservation(statement, observation)
                    if (statement.executeInsert() == -1L) {
                        CanonicalObservationWriteOutcome.StorageFailure(0, "insert")
                    } else {
                        CanonicalObservationWriteOutcome.Inserted(observation)
                    }
                } catch (failure: SQLiteException) {
                    // A concurrent writer may have inserted the same identity between the lookup and the insert.
                    val raced = findExisting(db, listOf(observation)).firstOrNull()
                    val outcome = if (raced == null) null else CanonicalObservationWriteContract.classify(
                        listOf(observation),
                        listOf(raced),
                    ).outcomes.single()
                    if (outcome != null && outcome !is CanonicalObservationWriteOutcome.Inserted) outcome
                    else CanonicalObservationWriteOutcome.StorageFailure(0, "insert")
                } finally {
                    statement.close()
                }
            }
        } catch (_: SQLiteException) {
            CanonicalObservationWriteOutcome.StorageFailure(0, "open_or_write")
        }
    }

    override fun appendAtomic(
        observations: List<CanonicalObservationRecord>,
        cancelled: () -> Boolean,
    ): CanonicalObservationWriteReport {
        if (observations.isEmpty()) return CanonicalObservationWriteReport(emptyList())
        // Invalid records and contradictions inside the batch are rejected before opening the helper.
        val preliminary = CanonicalObservationWriteContract.classify(observations)
        if (preliminary.wouldRequireRollback) {
            return CanonicalObservationWriteContract.rolledBackReport(preliminary, "invalid_or_conflict")
        }
        if (cancelled()) {
            return CanonicalObservationWriteContract.rolledBackReport(preliminary, "cancelled", cancelled = true)
        }
        return try {
            helperFactory(context).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                var inTransaction = false
                var statement: SQLiteStatement? = null
                var activeIndex: Int? = null
                var operation = "begin_transaction"
                var plan = preliminary
                try {
                    db.beginTransaction()
                    inTransaction = true
                    val existing = findExisting(db, observations)
                    plan = CanonicalObservationWriteContract.classify(observations, existing)
                    if (plan.wouldRequireRollback) {
                        return@use CanonicalObservationWriteContract.rolledBackReport(plan, "invalid_or_conflict")
                    }
                    if (cancelled()) {
                        return@use CanonicalObservationWriteContract.rolledBackReport(
                            plan, "cancelled", cancelled = true,
                        )
                    }
                    operation = "insert"
                    val insert = db.compileStatement(
                        """INSERT INTO observations
                           (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                           VALUES(?, ?, ?, ?, ?, ?, ?)"""
                    )
                    statement = insert
                    for ((index, outcome) in plan.outcomes.withIndex()) {
                        if (cancelled()) {
                            return@use CanonicalObservationWriteContract.rolledBackReport(
                                plan, "cancelled", cancelled = true,
                            )
                        }
                        if (outcome is CanonicalObservationWriteOutcome.Inserted) {
                            activeIndex = index
                            bindObservation(insert, outcome.record)
                            if (insert.executeInsert() == -1L) {
                                return@use CanonicalObservationWriteContract.rolledBackReport(
                                    plan, "storage_failure",
                                    failedIndex = index, failedOperation = "insert",
                                )
                            }
                        }
                    }
                    if (cancelled()) {
                        return@use CanonicalObservationWriteContract.rolledBackReport(
                            plan, "cancelled", cancelled = true,
                        )
                    }
                    operation = "commit"
                    beforeCommitForTest?.invoke()
                    if (cancelled()) {
                        return@use CanonicalObservationWriteContract.rolledBackReport(
                            plan, "cancelled", cancelled = true,
                        )
                    }
                    db.setTransactionSuccessful()
                    plan.copy(committed = true, cancelled = false)
                } catch (failure: SQLiteException) {
                    val failedIndex = if (operation == "commit" || operation == "begin_transaction") null else activeIndex
                    CanonicalObservationWriteContract.rolledBackReport(
                        plan, "storage_failure",
                        failedIndex = failedIndex, failedOperation = operation,
                    )
                } finally {
                    statement?.close()
                    if (inTransaction) db.endTransaction()
                }
            }
        } catch (_: SQLiteException) {
            CanonicalObservationWriteContract.rolledBackReport(
                preliminary, "storage_failure", failedOperation = "open_or_migrate",
            )
        }
    }

    private fun findExisting(db: SQLiteDatabase, records: List<CanonicalObservationRecord>): List<CanonicalObservationRecord> {
        val unique = LinkedHashMap<String, CanonicalObservationRecord>()
        records.forEach { unique.putIfAbsent(CanonicalObservationWriteContract.identityKey(it), it) }
        val found = ArrayList<CanonicalObservationRecord>()
        for (chunk in unique.values.chunked(200)) {
            val values = chunk.joinToString(",") {
                "(?, ?, CAST(? AS INTEGER), ?)"
            }
            val sql = """WITH ids(device_id, metric, measured_at_ms, sample_id) AS (VALUES $values)
                SELECT o.device_id, o.metric, o.measured_at_ms, o.value, o.unit, o.sample_id, o.received_at_ms
                FROM observations o
                JOIN ids i ON o.device_id = i.device_id AND o.metric = i.metric
                    AND o.measured_at_ms = CAST(i.measured_at_ms AS INTEGER) AND o.sample_id = i.sample_id"""
            val args = ArrayList<String>(chunk.size * 4)
            chunk.forEach { record ->
                args += record.deviceId
                args += record.metric
                args += record.measuredAtEpochMillis.toString()
                args += record.sampleId
            }
            db.rawQuery(sql, args.toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) {
                    found += CanonicalObservationRecord(
                        deviceId = cursor.getString(0),
                        metric = cursor.getString(1),
                        measuredAtEpochMillis = cursor.getLong(2),
                        value = cursor.getDouble(3),
                        unit = cursor.getString(4),
                        sampleId = cursor.getString(5),
                        receivedAtEpochMillis = if (cursor.isNull(6)) null else cursor.getLong(6),
                    )
                }
            }
        }
        return found
    }

    private fun bindObservation(statement: SQLiteStatement, record: CanonicalObservationRecord) {
        statement.clearBindings()
        statement.bindString(1, record.deviceId)
        statement.bindString(2, record.metric)
        statement.bindLong(3, record.measuredAtEpochMillis)
        statement.bindDouble(4, record.value)
        statement.bindString(5, record.unit)
        statement.bindString(6, record.sampleId)
        val received = record.receivedAtEpochMillis
        if (received == null) statement.bindNull(7) else statement.bindLong(7, received)
    }

    internal companion object {
        /** Deterministic test seam for the commit boundary; production leaves this null. */
        @Volatile internal var beforeCommitForTest: (() -> Unit)? = null
    }
}

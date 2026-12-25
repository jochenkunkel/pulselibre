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
private data class ExistingIdentity(
    val deviceId: String,
    val metric: String,
    val measuredAtEpochMillis: Long,
    val sampleId: String,
)

private fun CanonicalObservationRecord.existingIdentity(): ExistingIdentity =
    ExistingIdentity(deviceId, metric, measuredAtEpochMillis, sampleId)

internal class DatabaseCanonicalObservationStore(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
) : CanonicalObservationHistoryWritePort, CanonicalObservationLiveWritePort {
    override fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome {
        CanonicalObservationWriteContract.invalidReason(observation)?.let {
            return CanonicalObservationWriteOutcome.Invalid(0, observation, it)
        }
        return try {
            withCoordinatedSqliteWrite {
                var committed = false
                var commitFailure: SQLiteException? = null
                var bodyFailure: SQLiteException? = null
                var rollbackFailure: SQLiteException? = null
                var failedOperation: String? = null
                var racedOutcome: CanonicalObservationWriteOutcome? = null
                var inserted = false
                helperFactory(context).use { database ->
                    database.ensureHistoricalStoreCopied()
                    val db = database.writableDatabase
                    val existing = findExisting(db, listOf(observation)).firstOrNull()
                    val classified = CanonicalObservationWriteContract.classify(
                        listOf(observation),
                        listOfNotNull(existing),
                    ).outcomes.single()
                    if (classified !is CanonicalObservationWriteOutcome.Inserted) {
                        racedOutcome = classified
                        return@use
                    }
                    if (observation.provenance != null &&
                        fitProvenanceSampleIds(db, listOf(observation.sampleId)).isNotEmpty()) {
                        racedOutcome = CanonicalObservationWriteOutcome.Invalid(
                            0, observation, "fit_sample_id_overlap",
                        )
                        return@use
                    }
                    val provenance = observation.provenance
                    val insertObservation = db.compileStatement(
                        """INSERT INTO observations
                           (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                           VALUES(?, ?, ?, ?, ?, ?, ?)"""
                    )
                    val insertProvenance = if (provenance == null) null else db.compileStatement(
                        """INSERT INTO generic_observation_provenance
                           (device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                            source_kind, quality_code, time_basis, schema_version)
                           VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
                    )
                    var inTransaction = false
                    var operation = "insert"
                    try {
                        if (provenance == null) {
                            bindObservation(insertObservation, observation)
                            if (insertObservation.executeInsert() == -1L) {
                                racedOutcome = CanonicalObservationWriteOutcome.StorageFailure(0, "insert")
                            } else {
                                inserted = true
                            }
                        } else {
                            // Generic live write stays one-record confirmed, but observation+provenance commit together.
                            db.beginTransaction()
                            inTransaction = true
                            bindObservation(insertObservation, observation)
                            if (insertObservation.executeInsert() == -1L) {
                                racedOutcome = CanonicalObservationWriteOutcome.StorageFailure(0, "insert")
                            } else {
                                operation = "insert_provenance"
                                bindProvenance(insertProvenance!!, observation, provenance)
                                if (insertProvenance.executeInsert() == -1L) {
                                    racedOutcome = CanonicalObservationWriteOutcome.StorageFailure(0, "insert_provenance")
                                } else {
                                    operation = "commit"
                                    db.setTransactionSuccessful()
                                    try {
                                        endTransactionForTest?.invoke(db) ?: db.endTransaction()
                                        inTransaction = false
                                        committed = true
                                        inserted = true
                                    } catch (failure: SQLiteException) {
                                        inTransaction = false
                                        commitFailure = failure
                                    }
                                }
                            }
                        }
                    } catch (failure: SQLiteException) {
                        if (operation == "commit") {
                            commitFailure = failure
                        } else if (provenance == null) {
                            // A concurrent writer may have inserted the same identity between the lookup and the insert.
                            val raced = findExisting(db, listOf(observation)).firstOrNull()
                            val outcome = if (raced == null) null else CanonicalObservationWriteContract.classify(
                                listOf(observation),
                                listOf(raced),
                            ).outcomes.single()
                            if (outcome != null && outcome !is CanonicalObservationWriteOutcome.Inserted) {
                                racedOutcome = outcome
                            } else {
                                bodyFailure = failure
                                failedOperation = operation
                            }
                        } else {
                            bodyFailure = failure
                            failedOperation = operation
                        }
                    } finally {
                        if (inTransaction) {
                            try {
                                db.endTransaction()
                            } catch (failure: SQLiteException) {
                                rollbackFailure = failure
                            }
                        }
                        insertProvenance?.close()
                        insertObservation.close()
                    }
                }
                // The helper is closed here. If a native COMMIT failed and left the transaction active, closing
                // rolls it back before verification; commit failures are never reclassified as insert/duplicate.
                commitFailure?.let {
                    return@withCoordinatedSqliteWrite CanonicalObservationWriteOutcome.StorageFailure(0, "commit")
                }
                rollbackFailure?.let {
                    return@withCoordinatedSqliteWrite CanonicalObservationWriteOutcome.PersistenceUncertain(
                        0, observation, "rollback_failure"
                    )
                }
                bodyFailure?.let {
                    return@withCoordinatedSqliteWrite CanonicalObservationWriteOutcome.StorageFailure(
                        0, failedOperation ?: "write"
                    )
                }
                racedOutcome?.let { return@withCoordinatedSqliteWrite it }
                if (inserted) CanonicalObservationWriteOutcome.Inserted(observation)
                else CanonicalObservationWriteOutcome.StorageFailure(0, "write")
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
        val phaseObserver = atomicWritePhaseForTest
        phaseObserver?.invoke(AtomicWritePhase.PREPARED)
        return try {
            try {
            withCoordinatedSqliteWrite {
                phaseObserver?.invoke(AtomicWritePhase.GATE_ACQUIRED)
                var plan = preliminary
                var committed = false
                var commitFailure: SQLiteException? = null
                var bodyFailure: SQLiteException? = null
                var rollbackFailure: SQLiteException? = null
                var failedIndex: Int? = null
                var failedOperation: String? = null
                var earlyReport: CanonicalObservationWriteReport? = null
                helperFactory(context).use { database ->
                    database.ensureHistoricalStoreCopied()
                    val db = database.writableDatabase
                    var inTransaction = false
                    var statement: SQLiteStatement? = null
                    var activeIndex: Int? = null
                    var operation = "begin_transaction"
                    try {
                        db.beginTransaction()
                        inTransaction = true
                        val existing = findExisting(db, observations)
                        // Pure in-batch classification ran before the gate; reuse its outcome objects when the
                        // database has no matching rows. Existing-row conflicts are still classified inside this TX.
                        val classified = if (existing.isEmpty()) preliminary
                        else CanonicalObservationWriteContract.classify(observations, existing)
                        plan = rejectFitProvenanceOverlap(db, classified)
                        if (plan.wouldRequireRollback) {
                            earlyReport = CanonicalObservationWriteContract.rolledBackReport(plan, "invalid_or_conflict")
                            return@use
                        }
                        if (cancelled()) {
                            earlyReport = CanonicalObservationWriteContract.rolledBackReport(
                                plan, "cancelled", cancelled = true,
                            )
                            return@use
                        }
                        operation = "insert"
                        val insert = db.compileStatement(
                            """INSERT INTO observations
                               (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                               VALUES(?, ?, ?, ?, ?, ?, ?)"""
                        )
                        val insertProvenance = db.compileStatement(
                            """INSERT INTO generic_observation_provenance
                               (device_id, metric, measured_at_ms, sample_id, vendor, protocol, decoder_version,
                                source_kind, quality_code, time_basis, schema_version)
                               VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
                        )
                        statement = insert
                        try {
                            for ((index, outcome) in plan.outcomes.withIndex()) {
                                if (cancelled()) {
                                    earlyReport = CanonicalObservationWriteContract.rolledBackReport(
                                        plan, "cancelled", cancelled = true,
                                    )
                                    return@use
                                }
                                if (outcome is CanonicalObservationWriteOutcome.Inserted) {
                                    activeIndex = index
                                    bindObservation(insert, outcome.record)
                                    if (insert.executeInsert() == -1L) {
                                        earlyReport = CanonicalObservationWriteContract.rolledBackReport(
                                            plan, "storage_failure",
                                            failedIndex = index, failedOperation = "insert",
                                        )
                                        return@use
                                    }
                                    outcome.record.provenance?.let { provenance ->
                                        operation = "insert_provenance"
                                        bindProvenance(insertProvenance, outcome.record, provenance)
                                        if (insertProvenance.executeInsert() == -1L) {
                                            earlyReport = CanonicalObservationWriteContract.rolledBackReport(
                                                plan, "storage_failure",
                                                failedIndex = index, failedOperation = "insert_provenance",
                                            )
                                            return@use
                                        }
                                        operation = "insert"
                                    }
                                }
                            }
                        } finally {
                            insertProvenance.close()
                        }
                        if (cancelled()) {
                            earlyReport = CanonicalObservationWriteContract.rolledBackReport(
                                plan, "cancelled", cancelled = true,
                            )
                            return@use
                        }
                        operation = "commit"
                        beforeCommitForTest?.invoke()
                        if (cancelled()) {
                            earlyReport = CanonicalObservationWriteContract.rolledBackReport(
                                plan, "cancelled", cancelled = true,
                            )
                            return@use
                        }
                        db.setTransactionSuccessful()
                        try {
                            endTransactionForTest?.invoke(db) ?: db.endTransaction()
                            inTransaction = false
                            committed = true
                        } catch (failure: SQLiteException) {
                            // Android has already released its transaction stack; closing the helper below also
                            // rolls back any native transaction left active by the failed COMMIT.
                            inTransaction = false
                            commitFailure = failure
                        }
                    } catch (failure: SQLiteException) {
                        if (operation == "commit" && db.inTransaction()) {
                            commitFailure = failure
                        } else {
                            bodyFailure = failure
                            failedIndex = if (operation == "commit" || operation == "begin_transaction") null else activeIndex
                            failedOperation = operation
                        }
                    } finally {
                        try { statement?.close() } catch (_: SQLiteException) {}
                        if (inTransaction) {
                            if (db.inTransaction()) {
                                try {
                                    db.endTransaction()
                                } catch (failure: SQLiteException) {
                                    rollbackFailure = failure
                                }
                            }
                            inTransaction = false
                        }
                    }
                }
                // Transaction/helper closed. Commit error attribution must not become open_or_migrate or insert.
                commitFailure?.let {
                    val rollbackProven = verifyPlannedInsertsAbsent(plan)
                    return@withCoordinatedSqliteWrite if (rollbackProven) {
                        CanonicalObservationWriteContract.rolledBackReport(
                            plan, "commit_failure",
                            failedIndex = null, failedOperation = "commit",
                        )
                    } else {
                        CanonicalObservationWriteContract.uncertainReport(
                            plan, "commit_failure",
                            failedIndex = null, failedOperation = "commit",
                        )
                    }
                }
                rollbackFailure?.let {
                    return@withCoordinatedSqliteWrite CanonicalObservationWriteContract.uncertainReport(
                        plan, "rollback_failure",
                        failedIndex = failedIndex,
                        failedOperation = if (failedIndex == null) "rollback" else failedOperation,
                    )
                }
                bodyFailure?.let {
                    return@withCoordinatedSqliteWrite CanonicalObservationWriteContract.rolledBackReport(
                        plan, "storage_failure",
                        failedIndex = failedIndex, failedOperation = failedOperation,
                    )
                }
                earlyReport?.let { return@withCoordinatedSqliteWrite it }
                if (committed) plan.copy(committed = true, cancelled = false)
                else CanonicalObservationWriteContract.uncertainReport(
                    plan, "unknown_state",
                    failedIndex = null, failedOperation = "commit",
                )
            }
            } catch (_: SQLiteException) {
                CanonicalObservationWriteContract.rolledBackReport(
                    preliminary, "storage_failure", failedOperation = "open_or_migrate",
                )
            }
        } finally {
            phaseObserver?.invoke(AtomicWritePhase.GATE_RELEASED)
        }
    }

    /** Verifies that a failed COMMIT did not persist any planned insert before emitting RolledBack outcomes. */
    private fun verifyPlannedInsertsAbsent(plan: CanonicalObservationWriteReport): Boolean {
        val inserted = plan.outcomes.filterIsInstance<CanonicalObservationWriteOutcome.Inserted>().map { it.record }
        if (inserted.isEmpty()) return true
        return try {
            helperFactory(context).use { database ->
                database.ensureHistoricalStoreCopied()
                findExisting(database.readableDatabase, inserted).isEmpty()
            }
        } catch (_: Exception) {
            false
        }
    }

    /** FIT provenance sample IDs share the canonical sample_id namespace; accepted generic rows must not clash. */
    private fun fitProvenanceSampleIds(db: SQLiteDatabase, sampleIds: List<String>): Set<String> {
        if (sampleIds.isEmpty()) return emptySet()
        val hasFitSamples = db.rawQuery("SELECT 1 FROM fit_observation_provenance LIMIT 1", null)
            .use { it.moveToFirst() }
        if (!hasFitSamples) return emptySet()
        val result = LinkedHashSet<String>()
        val unique = if (sampleIds.size > 1) sampleIds.distinct() else sampleIds
        var start = 0
        while (start < unique.size) {
            val end = minOf(start + 200, unique.size)
            val chunk = unique.subList(start, end)
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT sample_id FROM fit_observation_provenance WHERE sample_id IN ($placeholders)",
                chunk.toTypedArray()
            ).use { cursor -> while (cursor.moveToNext()) result += cursor.getString(0) }
            start = end
        }
        return result
    }

    private fun rejectFitProvenanceOverlap(
        db: SQLiteDatabase,
        plan: CanonicalObservationWriteReport,
    ): CanonicalObservationWriteReport {
        val candidateSampleIds = ArrayList<String>()
        for (outcome in plan.outcomes) {
            if (outcome is CanonicalObservationWriteOutcome.Inserted && outcome.record.provenance != null) {
                candidateSampleIds += outcome.record.sampleId
            }
        }
        if (candidateSampleIds.isEmpty()) return plan
        val overlaps = fitProvenanceSampleIds(db, candidateSampleIds)
        if (overlaps.isEmpty()) return plan
        val replaced = ArrayList<CanonicalObservationWriteOutcome>(plan.outcomes.size)
        for (outcome in plan.outcomes) {
            if (outcome is CanonicalObservationWriteOutcome.Inserted && outcome.record.provenance != null &&
                outcome.record.sampleId in overlaps) {
                val index = replaced.size
                replaced += CanonicalObservationWriteOutcome.Invalid(index, outcome.record, "fit_sample_id_overlap")
            } else {
                replaced += outcome
            }
        }
        return plan.copy(outcomes = replaced)
    }

    private fun findExisting(db: SQLiteDatabase, records: List<CanonicalObservationRecord>): List<CanonicalObservationRecord> {
        val unique = HashMap<ExistingIdentity, CanonicalObservationRecord>(records.size.coerceAtLeast(1))
        for (record in records) unique.putIfAbsent(record.existingIdentity(), record)
        val uniqueRows = unique.values.toList()
        if (uniqueRows.isEmpty()) return emptyList()
        val found = ArrayList<CanonicalObservationRecord>()
        val placeholderChunk = "(?, ?, CAST(? AS INTEGER), ?)"
        var cachedCount = -1
        var cachedValues = ""
        var start = 0
        while (start < uniqueRows.size) {
            val end = minOf(start + 200, uniqueRows.size)
            val count = end - start
            if (count != cachedCount) {
                cachedCount = count
                cachedValues = List(count) { placeholderChunk }.joinToString(",")
            }
            val sql = """WITH ids(device_id, metric, measured_at_ms, sample_id) AS (VALUES $cachedValues)
                SELECT o.device_id, o.metric, o.measured_at_ms, o.value, o.unit, o.sample_id, o.received_at_ms,
                       gp.vendor, gp.protocol, gp.decoder_version, gp.source_kind, gp.quality_code,
                       gp.time_basis, gp.schema_version
                FROM observations o
                JOIN ids i ON o.device_id = i.device_id AND o.metric = i.metric
                    AND o.measured_at_ms = CAST(i.measured_at_ms AS INTEGER) AND o.sample_id = i.sample_id
                LEFT JOIN generic_observation_provenance gp ON gp.device_id = o.device_id
                    AND gp.metric = o.metric AND gp.measured_at_ms = o.measured_at_ms
                    AND gp.sample_id = o.sample_id"""
            val args = Array(count * 4) { "" }
            var arg = 0
            for (index in start until end) {
                val record = uniqueRows[index]
                args[arg++] = record.deviceId
                args[arg++] = record.metric
                args[arg++] = record.measuredAtEpochMillis.toString()
                args[arg++] = record.sampleId
            }
            db.rawQuery(sql, args).use { cursor ->
                while (cursor.moveToNext()) {
                    val provenance = if (cursor.isNull(10)) null else GenericObservationProvenance(
                        vendor = if (cursor.isNull(7)) null else GenericObservationProvenance.normalizeOptional(cursor.getString(7)),
                        protocol = if (cursor.isNull(8)) null else GenericObservationProvenance.normalizeOptional(cursor.getString(8)),
                        decoderVersion = if (cursor.isNull(9)) null else GenericObservationProvenance.normalizeOptional(cursor.getString(9)),
                        sourceKind = when (cursor.getString(10)) {
                            "LIVE" -> GenericObservationSourceKind.LIVE
                            "HISTORY" -> GenericObservationSourceKind.HISTORY
                            else -> error("Unknown generic provenance source kind")
                        },
                        qualityCode = if (cursor.isNull(11)) null else GenericObservationProvenance.normalizeOptional(cursor.getString(11)),
                        timeBasis = if (cursor.isNull(12)) null else GenericObservationProvenance.normalizeOptional(cursor.getString(12)),
                        schemaVersion = cursor.getInt(13),
                    )
                    found += CanonicalObservationRecord(
                        deviceId = cursor.getString(0),
                        metric = cursor.getString(1),
                        measuredAtEpochMillis = cursor.getLong(2),
                        value = cursor.getDouble(3),
                        unit = cursor.getString(4),
                        sampleId = cursor.getString(5),
                        receivedAtEpochMillis = if (cursor.isNull(6)) null else cursor.getLong(6),
                        provenance = provenance,
                    )
                }
            }
            start = end
        }
        return found
    }

    private fun bindProvenance(
        statement: SQLiteStatement,
        record: CanonicalObservationRecord,
        provenance: GenericObservationProvenance,
    ) {
        statement.bindString(1, record.deviceId)
        statement.bindString(2, record.metric)
        statement.bindLong(3, record.measuredAtEpochMillis)
        statement.bindString(4, record.sampleId)
        if (provenance.vendor == null) statement.bindNull(5) else statement.bindString(5, provenance.vendor)
        if (provenance.protocol == null) statement.bindNull(6) else statement.bindString(6, provenance.protocol)
        if (provenance.decoderVersion == null) statement.bindNull(7)
        else statement.bindString(7, provenance.decoderVersion)
        statement.bindString(8, provenance.sourceKind.name)
        if (provenance.qualityCode == null) statement.bindNull(9)
        else statement.bindString(9, provenance.qualityCode)
        if (provenance.timeBasis == null) statement.bindNull(10)
        else statement.bindString(10, provenance.timeBasis)
        statement.bindLong(11, provenance.schemaVersion.toLong())
    }

    private fun bindObservation(statement: SQLiteStatement, record: CanonicalObservationRecord) {
        statement.bindString(1, record.deviceId)
        statement.bindString(2, record.metric)
        statement.bindLong(3, record.measuredAtEpochMillis)
        statement.bindDouble(4, record.value)
        statement.bindString(5, record.unit)
        statement.bindString(6, record.sampleId)
        val received = record.receivedAtEpochMillis
        if (received == null) statement.bindNull(7) else statement.bindLong(7, received)
    }

    internal enum class AtomicWritePhase { PREPARED, GATE_ACQUIRED, GATE_RELEASED }

    internal companion object {
        /** Deterministic measurement seam around the atomic write gate; production leaves this null. */
        @Volatile internal var atomicWritePhaseForTest: ((AtomicWritePhase) -> Unit)? = null
        /** Deterministic test seam for the commit boundary; production leaves this null. */
        @Volatile internal var beforeCommitForTest: (() -> Unit)? = null
        /** Deterministic test seam for the actual endTransaction boundary; production leaves this null. */
        @Volatile internal var endTransactionForTest: ((SQLiteDatabase) -> Unit)? = null
    }
}

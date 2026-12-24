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
            withCoordinatedSqliteWrite {
            helperFactory(context).use { database ->
                database.ensureHistoricalStoreCopied()
                val db = database.writableDatabase
                val existing = findExisting(db, listOf(observation)).firstOrNull()
                val classified = CanonicalObservationWriteContract.classify(
                    listOf(observation),
                    listOfNotNull(existing),
                ).outcomes.single()
                if (classified !is CanonicalObservationWriteOutcome.Inserted) return@use classified
                if (observation.provenance != null && fitProvenanceSampleIds(db, listOf(observation.sampleId)).isNotEmpty()) {
                    return@use CanonicalObservationWriteOutcome.Invalid(0, observation, "fit_sample_id_overlap")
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
                try {
                    if (provenance == null) {
                        bindObservation(insertObservation, observation)
                        if (insertObservation.executeInsert() == -1L) {
                            CanonicalObservationWriteOutcome.StorageFailure(0, "insert")
                        } else {
                            CanonicalObservationWriteOutcome.Inserted(observation)
                        }
                    } else {
                        // Generic live write stays one-record confirmed, but observation+provenance commit together.
                        var inTransaction = false
                        try {
                            db.beginTransaction()
                            inTransaction = true
                            bindObservation(insertObservation, observation)
                            if (insertObservation.executeInsert() == -1L) {
                                CanonicalObservationWriteOutcome.StorageFailure(0, "insert")
                            } else {
                                bindProvenance(insertProvenance!!, observation, provenance)
                                if (insertProvenance.executeInsert() == -1L) {
                                    CanonicalObservationWriteOutcome.StorageFailure(0, "insert_provenance")
                                } else {
                                    db.setTransactionSuccessful()
                                    CanonicalObservationWriteOutcome.Inserted(observation)
                                }
                            }
                        } finally {
                            if (inTransaction) db.endTransaction()
                        }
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
                    insertProvenance?.close()
                    insertObservation.close()
                }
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
            withCoordinatedSqliteWrite {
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
                    plan = rejectFitProvenanceOverlap(db, CanonicalObservationWriteContract.classify(observations, existing))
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
                                outcome.record.provenance?.let { provenance ->
                                    operation = "insert_provenance"
                                    bindProvenance(insertProvenance, outcome.record, provenance)
                                    if (insertProvenance.executeInsert() == -1L) {
                                        return@use CanonicalObservationWriteContract.rolledBackReport(
                                            plan, "storage_failure",
                                            failedIndex = index, failedOperation = "insert_provenance",
                                        )
                                    }
                                    operation = "insert"
                                }
                            }
                        }
                    } finally {
                        insertProvenance.close()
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
            }
        } catch (_: SQLiteException) {
            CanonicalObservationWriteContract.rolledBackReport(
                preliminary, "storage_failure", failedOperation = "open_or_migrate",
            )
        }
    }

    /** FIT provenance sample IDs share the canonical sample_id namespace; accepted generic rows must not clash. */
    private fun fitProvenanceSampleIds(db: SQLiteDatabase, sampleIds: List<String>): Set<String> {
        val result = LinkedHashSet<String>()
        for (chunk in sampleIds.distinct().chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT sample_id FROM fit_observation_provenance WHERE sample_id IN ($placeholders)",
                chunk.toTypedArray()
            ).use { cursor -> while (cursor.moveToNext()) result += cursor.getString(0) }
        }
        return result
    }

    private fun rejectFitProvenanceOverlap(
        db: SQLiteDatabase,
        plan: CanonicalObservationWriteReport,
    ): CanonicalObservationWriteReport {
        val candidateIds = plan.outcomes.mapIndexedNotNull { index, outcome ->
            if (outcome is CanonicalObservationWriteOutcome.Inserted && outcome.record.provenance != null) {
                index to outcome.record.sampleId
            } else null
        }
        if (candidateIds.isEmpty()) return plan
        val overlaps = fitProvenanceSampleIds(db, candidateIds.map { it.second })
        if (overlaps.isEmpty()) return plan
        val outcomeById = candidateIds.associate { it.first to it.second }
        return plan.copy(outcomes = plan.outcomes.mapIndexed { index, outcome ->
            val sampleId = outcomeById[index]
            if (sampleId != null && sampleId in overlaps && outcome is CanonicalObservationWriteOutcome.Inserted) {
                CanonicalObservationWriteOutcome.Invalid(index, outcome.record, "fit_sample_id_overlap")
            } else outcome
        })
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
                SELECT o.device_id, o.metric, o.measured_at_ms, o.value, o.unit, o.sample_id, o.received_at_ms,
                       gp.vendor, gp.protocol, gp.decoder_version, gp.source_kind, gp.quality_code,
                       gp.time_basis, gp.schema_version
                FROM observations o
                JOIN ids i ON o.device_id = i.device_id AND o.metric = i.metric
                    AND o.measured_at_ms = CAST(i.measured_at_ms AS INTEGER) AND o.sample_id = i.sample_id
                LEFT JOIN generic_observation_provenance gp ON gp.device_id = o.device_id
                    AND gp.metric = o.metric AND gp.measured_at_ms = o.measured_at_ms
                    AND gp.sample_id = o.sample_id"""
            val args = ArrayList<String>(chunk.size * 4)
            chunk.forEach { record ->
                args += record.deviceId
                args += record.metric
                args += record.measuredAtEpochMillis.toString()
                args += record.sampleId
            }
            db.rawQuery(sql, args.toTypedArray()).use { cursor ->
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
        }
        return found
    }

    private fun bindProvenance(
        statement: SQLiteStatement,
        record: CanonicalObservationRecord,
        provenance: GenericObservationProvenance,
    ) {
        statement.clearBindings()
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

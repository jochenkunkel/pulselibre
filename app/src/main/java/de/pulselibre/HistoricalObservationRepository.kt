package de.pulselibre

import android.database.Cursor
import android.content.Context
import java.time.Instant

/**
 * Read-only, time-bounded access to canonical historical observations.
 *
 * The repository performs the additive legacy copy before reading, so callers
 * need not know which SQLite file originally held a migrated observation.
 */
class HistoricalObservationRepository(private val context: Context) : HistoricalObservationProjectionQueryPort {
    override fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation? =
        CirqaDatabase(context).use { database ->
            database.ensureHistoricalStoreCopied()
            latestInSession(database.readableDatabase, query)
        }

    /** Keeps the typed latest query usable inside a caller's existing database session. */
    internal fun latestInSession(
        database: android.database.sqlite.SQLiteDatabase,
        query: LatestHistoricalObservationQuery
    ): HistoricalObservation? {
        val metrics = query.metrics.sorted()
        val where = StringBuilder(if (metrics.size == 1) "o.metric = ?" else
            "o.metric IN (${metrics.joinToString(",") { "?" }})")
        val args = metrics.toMutableList()
        query.deviceId?.let {
            where.append(" AND o.device_id = ?")
            args += it
        }
        query.source?.let {
            where.append(sourcePredicate(it))
        }
        query.beforeEpochMillisExclusive?.let {
            where.append(" AND o.measured_at_ms < ?")
            args += it.toString()
        }
        return database.rawQuery(
            """SELECT o.device_id, o.metric, o.measured_at_ms, o.value, o.unit,
                      o.sample_id, o.received_at_ms, o.source_sha256, o.record_ordinal,
                      o.global_message_number, o.field_number, o.quality, o.decoder_version,
                      o.timestamp_origin, o.generic_vendor, o.generic_protocol,
                      o.generic_decoder_version, o.generic_source_kind, o.generic_quality_code,
                      o.generic_time_basis, o.generic_schema_version
               FROM ($OBSERVATION_SOURCE) AS o
               WHERE $where
               ORDER BY o.measured_at_ms DESC, o.device_id DESC, o.metric DESC, o.sample_id DESC
               LIMIT 1""",
            args.toTypedArray()
        ).use { cursor -> if (cursor.moveToNext()) cursor.toObservation() else null }
    }

    override fun read(query: HistoricalObservationQuery): HistoricalObservationPage =
        CirqaDatabase(context).use { database ->
            database.ensureHistoricalStoreCopied()
            readHistoricalObservationPage(database.readableDatabase, query)
        }

    /** Keeps the typed page query usable inside a caller's existing database session. */
    internal fun readHistoricalObservationPage(
        db: android.database.sqlite.SQLiteDatabase,
        query: HistoricalObservationQuery
    ): HistoricalObservationPage {
        val where = StringBuilder("o.measured_at_ms >= ? AND o.measured_at_ms < ?")
        val args = mutableListOf(
            query.startInclusive.toEpochMilli().toString(),
            query.endExclusive.toEpochMilli().toString()
        )
        query.metric?.let {
            where.append(" AND o.metric = ?")
            args += it
        }
        query.metrics?.sorted()?.let { metrics ->
            where.append(" AND o.metric IN (${metrics.joinToString(",") { "?" }})")
            args.addAll(metrics)
        }
        query.deviceId?.let {
            where.append(" AND o.device_id = ?")
            args += it
        }
        query.source?.let {
            where.append(sourcePredicate(it))
        }
        query.after?.let { cursor ->
            where.append(
                """ AND (o.measured_at_ms > ? OR
                    (o.measured_at_ms = ? AND (o.device_id > ? OR
                        (o.device_id = ? AND (o.metric > ? OR
                            (o.metric = ? AND o.sample_id > ?))))))"""
            )
            args += cursor.measuredAtEpochMillis.toString()
            args += cursor.measuredAtEpochMillis.toString()
            args += cursor.deviceId
            args += cursor.deviceId
            args += cursor.metric
            args += cursor.metric
            args += cursor.sampleId
        }
        args += (query.limit + 1).toString()

        val rows = db.rawQuery(
            """SELECT o.device_id, o.metric, o.measured_at_ms, o.value, o.unit,
                      o.sample_id, o.received_at_ms, o.source_sha256, o.record_ordinal,
                      o.global_message_number, o.field_number, o.quality, o.decoder_version,
                      o.timestamp_origin, o.generic_vendor, o.generic_protocol,
                      o.generic_decoder_version, o.generic_source_kind, o.generic_quality_code,
                      o.generic_time_basis, o.generic_schema_version
               FROM ($OBSERVATION_SOURCE) AS o
               WHERE $where
               ORDER BY o.measured_at_ms, o.device_id, o.metric, o.sample_id
               LIMIT ?""",
            args.toTypedArray()
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toObservation())
            }
        }
        return historicalObservationPage(rows, query.limit)
    }

    override fun count(query: HistoricalObservationCountQuery): Long =
        CirqaDatabase(context).use { database ->
            database.ensureHistoricalStoreCopied()
            val where = StringBuilder("o.measured_at_ms >= ? AND o.measured_at_ms < ?")
            val args = mutableListOf(
                query.startInclusive.toEpochMilli().toString(),
                query.endExclusive.toEpochMilli().toString()
            )
            query.metric?.let {
                where.append(" AND o.metric = ?")
                args += it
            }
            query.deviceId?.let {
                where.append(" AND o.device_id = ?")
                args += it
            }
            database.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM ($OBSERVATION_SOURCE) AS o WHERE $where",
                args.toTypedArray()
            ).use { cursor ->
                check(cursor.moveToFirst()) { "observation count query returned no result" }
                cursor.getLong(0)
            }
        }

    override fun scienceProjection(query: HistoricalObservationProjectionQuery): HistoricalObservationProjection =
        CirqaDatabase(context).use { database ->
            database.ensureHistoricalStoreCopied()
            readScienceProjection(database.readableDatabase, query)
        }

    /** Bounded read used by the science dashboard; storage refresh, inventory, and series reads stay below the UI. */
    internal fun readScienceDashboard(
        startMs: Long,
        endMs: Long,
        specs: List<ScienceSeriesSpec>,
        isCurrent: () -> Boolean,
        afterProjectionRefresh: () -> Unit = {}
    ): ScienceDashboardReadResult {
        var inventory = CaptureInventory.EMPTY
        return try {
            val series = UnifiedMeasurements.retryWhileBusy {
                if (!isCurrent()) throw java.util.concurrent.CancellationException("science read superseded")
                CirqaDatabase(context).use { database ->
                    database.ensureHistoricalStoreCopied()
                    inventory = CaptureInventory.load(database.readableDatabase)
                    UnifiedMeasurements(database.writableDatabase).refreshForRead()
                    afterProjectionRefresh()
                    val fitRead = HashMap<ScienceFitSeriesAdapter.Metric, List<HistoricalObservation>>()
                    specs.associate { spec ->
                        if (!isCurrent()) throw java.util.concurrent.CancellationException("science read superseded")
                        val fit = ScienceSeriesLoader.verifiedFitSource(spec)
                        val data = if (fit != null) {
                            val rows = fitRead.getOrPut(fit.metric) {
                                ScienceFitSeriesAdapter.readVerifiedObservations(
                                    readPage = { query -> readHistoricalObservationPage(database.readableDatabase, query) },
                                    metric = fit.metric,
                                    rangeStartMs = startMs,
                                    rangeEndExclusiveMs = endMs + 1
                                )
                            }
                            ScienceFitSeriesAdapter.verifiedSeries(fit.metric, rows, startMs, endMs + 1, fit.kind)
                        } else {
                            ScienceSeriesLoader.load(spec, startMs, endMs) { query ->
                                readScienceProjection(database.readableDatabase, query)
                            }
                        }
                        spec.key to data
                    }
                }
            }
            ScienceDashboardReadResult(inventory, series)
        } catch (_: Exception) {
            ScienceDashboardReadResult(inventory, null)
        } catch (_: OutOfMemoryError) {
            ScienceDashboardReadResult(inventory, null)
        }
    }

    private fun Cursor.toObservation(): HistoricalObservation {
        val provenance = if (isNull(7)) null else HistoricalObservation.Provenance(
            sourceFileSha256 = getString(7),
            recordOrdinal = getInt(8),
            globalMessageNumber = getInt(9),
            fieldNumber = getInt(10),
            quality = getString(11),
            decoderVersion = getString(12),
            timestampOrigin = getString(13)
        )
        val generic = if (isNull(20)) null else GenericObservationProvenance(
            vendor = if (isNull(14)) null else GenericObservationProvenance.normalizeOptional(getString(14)),
            protocol = if (isNull(15)) null else GenericObservationProvenance.normalizeOptional(getString(15)),
            decoderVersion = if (isNull(16)) null else GenericObservationProvenance.normalizeOptional(getString(16)),
            sourceKind = when (getString(17)) {
                "LIVE" -> GenericObservationSourceKind.LIVE
                "HISTORY" -> GenericObservationSourceKind.HISTORY
                else -> error("Unknown generic provenance source kind")
            },
            qualityCode = if (isNull(18)) null else GenericObservationProvenance.normalizeOptional(getString(18)),
            timeBasis = if (isNull(19)) null else GenericObservationProvenance.normalizeOptional(getString(19)),
            schemaVersion = getInt(20)
        )
        return HistoricalObservation(
            deviceId = getString(0),
            metric = getString(1),
            measuredAt = Instant.ofEpochMilli(getLong(2)),
            value = getDouble(3),
            unit = getString(4),
            sampleId = getString(5),
            receivedAt = if (isNull(6)) null else Instant.ofEpochMilli(getLong(6)),
            provenance = provenance,
            genericProvenance = generic,
        )
    }

    private fun sourcePredicate(source: HistoricalObservationSource): String = when (source) {
        HistoricalObservationSource.FIT -> " AND o.source_sha256 IS NOT NULL"
        HistoricalObservationSource.GENERIC ->
            " AND o.source_sha256 IS NULL AND o.generic_source_kind IS NOT NULL"
        HistoricalObservationSource.UNATTRIBUTED ->
            " AND o.source_sha256 IS NULL AND o.generic_source_kind IS NULL"
    }

    private companion object {
        const val OBSERVATION_SOURCE = """
            SELECT r.device_id, r.metric, r.measured_at_ms, r.value, r.unit,
                   r.sample_id, r.received_at_ms, NULL AS source_sha256,
                   NULL AS record_ordinal, NULL AS global_message_number,
                   NULL AS field_number, NULL AS quality, NULL AS decoder_version,
                   NULL AS timestamp_origin,
                   gp.vendor AS generic_vendor, gp.protocol AS generic_protocol,
                   gp.decoder_version AS generic_decoder_version,
                   gp.source_kind AS generic_source_kind, gp.quality_code AS generic_quality_code,
                   gp.time_basis AS generic_time_basis, gp.schema_version AS generic_schema_version
            FROM observations r
            LEFT JOIN fit_observation_provenance p ON p.sample_id = r.sample_id
            LEFT JOIN generic_observation_provenance gp ON gp.device_id = r.device_id
                AND gp.metric = r.metric AND gp.measured_at_ms = r.measured_at_ms
                AND gp.sample_id = r.sample_id
            WHERE p.sample_id IS NULL
            UNION ALL
            SELECT g.device_id, g.metric, g.measured_at_ms, g.value, g.unit,
                   g.sample_id, g.received_at_ms, f.source_sha256, g.record_ordinal,
                   g.global_message_number, g.field_number, g.quality,
                   f.decoder_version, g.timestamp_origin,
                   NULL, NULL, NULL, NULL, NULL, NULL, NULL
            FROM fit_generation_observations g
            JOIN fit_active_generations a ON a.generation_id = g.generation_id
            JOIN fit_decoder_generations f ON f.generation_id = g.generation_id
        """
    }
}

/** SQLite adapter for the typed science projection contract. The dashboard never supplies SQL fragments. */
internal fun readScienceProjection(
    db: android.database.sqlite.SQLiteDatabase,
    query: HistoricalObservationProjectionQuery
): HistoricalObservationProjection {
    data class Aggregate(var count: Long, var sum: Double, var minimum: Double, var maximum: Double) {
        fun add(nextCount: Long, nextSum: Double, nextMinimum: Double, nextMaximum: Double) {
            count += nextCount
            sum += nextSum
            minimum = minOf(minimum, nextMinimum)
            maximum = maxOf(maximum, nextMaximum)
        }
    }

    val baseWhere = listOf(
        "origin = ?",
        "metric = ?",
        "unit = ?",
        "measured_at_ms >= ?",
        "measured_at_ms <= ?"
    ).joinToString(" AND ")
    val valuePredicate = buildList {
        query.validValues.minimum?.let { add("value ${if (query.validValues.minimumInclusive) ">=" else ">"} ?") }
        query.validValues.maximum?.let { add("value ${if (query.validValues.maximumInclusive) "<=" else "<"} ?") }
    }.joinToString(" AND ")
    val where = "$baseWhere AND $valuePredicate"
    val baseArgs = buildList {
        add(if (query.origin == HistoricalProjectionOrigin.BAND) MeasurementOrigin.BAND.code else MeasurementOrigin.LIVE.code)
        add(query.metric)
        add(query.unit)
        add(query.startInclusiveMs.toString())
        add(query.endInclusiveMs.toString())
    }
    val valueArgs = buildList {
        query.validValues.minimum?.let { add(it.toString()) }
        query.validValues.maximum?.let { add(it.toString()) }
    }
    val bucketSize = query.bucketWidthMs
    val buckets = java.util.TreeMap<Long, Aggregate>()
    db.rawQuery(
        """SELECT (measured_at_ms - ${query.startInclusiveMs}) / $bucketSize AS bucket_index,
                  COUNT(*), SUM(value), MIN(value), MAX(value)
           FROM unified_measurements WHERE $where GROUP BY bucket_index ORDER BY bucket_index""",
        (baseArgs + valueArgs).toTypedArray()
    ).use { cursor ->
        while (cursor.moveToNext()) {
            buckets[cursor.getLong(0)] = Aggregate(
                cursor.getLong(1), cursor.getDouble(2), cursor.getDouble(3), cursor.getDouble(4)
            )
        }
    }

    val compacted = when (query.origin) {
        HistoricalProjectionOrigin.BAND -> ObservationRollups.forDisplay(db, query.startInclusiveMs, query.endInclusiveMs)
            .filter { ObservationRollups.KINDS[it.metric] == ObservationRollups.Kind.GAUGE }
        HistoricalProjectionOrigin.LIVE -> LiveRollups.forDisplay(db, query.startInclusiveMs, query.endInclusiveMs)
            .filter { LiveRollups.KINDS[it.metric] == LiveRollups.Kind.GAUGE }
    }
    val compactedBuckets = compacted.asSequence()
        .filter { it.metric == query.metric && it.unit == query.unit && it.count > 0 }
        .filter { it.sum.isFinite() && it.min.isFinite() && it.max.isFinite() }
        .mapNotNull { rollup ->
            val midpoint = (rollup.startMs + rollup.endMs) / 2
            if (midpoint < query.startInclusiveMs || midpoint > query.endInclusiveMs) return@mapNotNull null
            HistoricalObservationProjectionBucket(
                index = (midpoint - query.startInclusiveMs) / bucketSize,
                count = rollup.count,
                sum = rollup.sum,
                minimum = rollup.min,
                maximum = rollup.max
            )
        }
        .toList()

    val statusCase = if (query.statusValues.isEmpty()) "0" else {
        "CASE WHEN value IN (${query.statusValues.sorted().joinToString(",") { "?" }}) THEN 1 ELSE 0 END"
    }
    val flaggedArgs = query.statusValues.sorted().map(Double::toString) + baseArgs + valueArgs
    val flagged = db.rawQuery(
        """SELECT measured_at_ms, value, $statusCase FROM unified_measurements
           WHERE $baseWhere AND NOT ($valuePredicate)
           ORDER BY measured_at_ms LIMIT ${query.maxFlaggedRows}""",
        flaggedArgs.toTypedArray()
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(
                HistoricalObservationProjectionFlag(cursor.getLong(0), cursor.getDouble(1), cursor.getInt(2) == 1)
            )
        }
    }
    return HistoricalObservationProjection(mergeProjectionBuckets(
        buckets.map { (index, aggregate) ->
            HistoricalObservationProjectionBucket(index, aggregate.count, aggregate.sum, aggregate.minimum, aggregate.maximum)
        }, compactedBuckets
    ), flagged)
}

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
class HistoricalObservationRepository(private val context: Context) : HistoricalObservationQueryPort {
    override fun latest(query: LatestHistoricalObservationQuery): HistoricalObservation? =
        CirqaDatabase(context).use { database ->
            database.ensureHistoricalStoreCopied()
            val metrics = query.metrics.sorted()
            val where = StringBuilder(if (metrics.size == 1) "o.metric = ?" else
                "o.metric IN (${metrics.joinToString(",") { "?" }})")
            val args = metrics.toMutableList()
            query.deviceId?.let {
                where.append(" AND o.device_id = ?")
                args += it
            }
            query.source?.let {
                where.append(if (it == HistoricalObservationSource.FIT) " AND o.source_sha256 IS NOT NULL" else " AND o.source_sha256 IS NULL")
            }
            query.beforeEpochMillisExclusive?.let {
                where.append(" AND o.measured_at_ms < ?")
                args += it.toString()
            }
            database.readableDatabase.rawQuery(
                """SELECT o.device_id, o.metric, o.measured_at_ms, o.value, o.unit,
                          o.sample_id, o.received_at_ms, o.source_sha256, o.record_ordinal,
                          o.global_message_number, o.field_number, o.quality, o.decoder_version,
                          o.timestamp_origin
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
                where.append(if (it == HistoricalObservationSource.FIT)
                    " AND o.source_sha256 IS NOT NULL" else " AND o.source_sha256 IS NULL")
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

            val rows = database.readableDatabase.rawQuery(
                """SELECT o.device_id, o.metric, o.measured_at_ms, o.value, o.unit,
                          o.sample_id, o.received_at_ms, o.source_sha256, o.record_ordinal,
                          o.global_message_number, o.field_number, o.quality, o.decoder_version,
                          o.timestamp_origin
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
            val hasMore = rows.size > query.limit
            val page = rows.take(query.limit)
            val next = if (hasMore) page.last().let {
                HistoricalObservationQuery.Cursor(
                    measuredAtEpochMillis = it.measuredAt.toEpochMilli(),
                    deviceId = it.deviceId,
                    metric = it.metric,
                    sampleId = it.sampleId
                )
            } else null
            HistoricalObservationPage(page, next)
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
        return HistoricalObservation(
            deviceId = getString(0),
            metric = getString(1),
            measuredAt = Instant.ofEpochMilli(getLong(2)),
            value = getDouble(3),
            unit = getString(4),
            sampleId = getString(5),
            receivedAt = if (isNull(6)) null else Instant.ofEpochMilli(getLong(6)),
            provenance = provenance
        )
    }

    private companion object {
        const val OBSERVATION_SOURCE = """
            SELECT r.device_id, r.metric, r.measured_at_ms, r.value, r.unit,
                   r.sample_id, r.received_at_ms, NULL AS source_sha256,
                   NULL AS record_ordinal, NULL AS global_message_number,
                   NULL AS field_number, NULL AS quality, NULL AS decoder_version,
                   NULL AS timestamp_origin
            FROM observations r
            LEFT JOIN fit_observation_provenance p ON p.sample_id = r.sample_id
            WHERE p.sample_id IS NULL
            UNION ALL
            SELECT g.device_id, g.metric, g.measured_at_ms, g.value, g.unit,
                   g.sample_id, g.received_at_ms, f.source_sha256, g.record_ordinal,
                   g.global_message_number, g.field_number, g.quality,
                   f.decoder_version, g.timestamp_origin
            FROM fit_generation_observations g
            JOIN fit_active_generations a ON a.generation_id = g.generation_id
            JOIN fit_decoder_generations f ON f.generation_id = g.generation_id
        """
    }
}

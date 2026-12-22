package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.time.Instant

/**
 * SQLite adapter preserving the FIT history reads: one helper + historical copy + projection refresh for a window,
 * the same bounded points query/limit, summary counts/availability, and the repository's typed latest FIT query
 * executed in the same session. Standalone latest lookups keep the repository's one-helper session.
 */
internal class DatabaseFitHistoryReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) }
) : FitHistoryReadPort {
    private val repository = HistoricalObservationRepository(context)

    override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot =
        helperFactory(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val unified = UnifiedMeasurements(helper.writableDatabase)
            unified.refreshForRead()
            val series = request.series
            val startMs = request.start.toEpochMilli()
            val endMs = request.end.toEpochMilli()
            val rows = unified.points(
                MeasurementOrigin.BAND, series.metric, startMs, endMs, FitHistoryMapping.MAX_POINTS + 1
            )
            val (kinds, duplicates) = unified.bandSummaryCounts(series.metric, startMs, endMs)
            FitHistoryWindowSnapshot(
                rows = rows,
                available = unified.exists(MeasurementOrigin.BAND, series.metric),
                truncated = rows.size > FitHistoryMapping.MAX_POINTS,
                newest = latestInSession(helper.readableDatabase, series.metric, newestCutoff()),
                kinds = kinds,
                duplicates = duplicates
            )
        }

    override fun latest(request: FitHistoryLatestRequest): Instant? =
        helperFactory(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            latestInSession(helper.readableDatabase, request.metric, request.notAfter)
        }

    private fun latestInSession(db: SQLiteDatabase, metric: String, notAfter: Instant): Instant? {
        val notAfterEpochMillis = notAfter.toEpochMilli()
        return repository.latestInSession(
            db,
            LatestHistoricalObservationQuery(
                metric = metric,
                beforeEpochMillisExclusive = notAfterEpochMillis.takeIf { it != Long.MAX_VALUE }?.plus(1),
                source = HistoricalObservationSource.FIT
            )
        )?.measuredAt
    }

    private fun newestCutoff(): Instant = Instant.ofEpochMilli(Long.MAX_VALUE / 4)
}

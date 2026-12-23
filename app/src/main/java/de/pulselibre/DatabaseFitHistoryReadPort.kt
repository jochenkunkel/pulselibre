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

    /**
     * Typed variant using the existing repository page query on the same helper after the normal historical copy
     * and projection refresh. The existing reduced [read] query remains untouched. The page's snapshot version is
     * carried through as-is (currently null) and never fabricated.
     */
    override fun readTyped(request: FitHistorySeriesReadRequest): FitHistoryTypedWindowSnapshot =
        helperFactory(context).use { helper ->
            helper.ensureHistoricalStoreCopied()
            val unified = UnifiedMeasurements(helper.writableDatabase)
            unified.refreshForRead()
            val series = request.series
            val startMs = request.start.toEpochMilli()
            val endMs = request.end.toEpochMilli()
            val maxPoints = FitHistoryMapping.MAX_POINTS
            val collected = ArrayList<HistoricalObservation>()
            var after: HistoricalObservationQuery.Cursor? = null
            var truncated = false
            while (collected.size <= maxPoints) {
                // Existing repository page query enforces limit <= 5000; use bounded keyset pages rather than
                // exceeding the guard or silently truncating at 5000. No new SQL shape is introduced.
                val limit = minOf(5_000, maxPoints + 1 - collected.size)
                val page = repository.readHistoricalObservationPage(
                    helper.readableDatabase,
                    HistoricalObservationQuery(
                        startInclusive = request.start,
                        endExclusive = request.end,
                        metric = series.metric,
                        source = HistoricalObservationSource.FIT,
                        limit = limit,
                        after = after,
                    )
                )
                collected += page.observations
                if (collected.size > maxPoints) {
                    truncated = true
                    break
                }
                val next = page.next
                if (next == null) break
                if (collected.size == maxPoints) {
                    truncated = true
                    break
                }
                after = next
            }
            val (kinds, duplicates) = unified.bandSummaryCounts(series.metric, startMs, endMs)
            FitHistoryTypedWindowSnapshot(
                observations = collected.take(maxPoints).distinctBy {
                    listOf(it.deviceId, it.metric, it.measuredAt, it.sampleId)
                },
                available = unified.exists(MeasurementOrigin.BAND, series.metric),
                truncated = truncated,
                newest = latestInSession(helper.readableDatabase, series.metric, newestCutoff()),
                kinds = kinds,
                duplicates = duplicates,
                snapshotVersion = null,
            )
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

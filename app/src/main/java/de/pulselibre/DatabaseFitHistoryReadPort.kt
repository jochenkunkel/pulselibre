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
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    /** Shared session for the overview tile batch; null keeps the one-helper-per-call standalone contract. */
    private val sharedHelper: CirqaDatabase? = null,
) : FitHistoryReadPort {
    private val repository = HistoricalObservationRepository(context)
    private val sharedLock = Any()
    private var sharedPrepared = false
    private var sharedUnified: UnifiedMeasurements? = null

    private inline fun <T> withHelper(block: (CirqaDatabase) -> T): T =
        if (sharedHelper != null) block(sharedHelper) else helperFactory(context).use(block)

    /** Shared batch session prepares the legacy copy and unified projection once instead of once per metric. */
    private fun prepareShared(helper: CirqaDatabase) {
        if (sharedHelper == null) {
            helper.ensureHistoricalStoreCopied()
            return
        }
        synchronized(sharedLock) {
            if (!sharedPrepared) {
                helper.ensureHistoricalStoreCopied()
                sharedPrepared = true
            }
        }
    }

    private fun unifiedFor(helper: CirqaDatabase): UnifiedMeasurements {
        if (sharedHelper == null) {
            return UnifiedMeasurements(helper.writableDatabase).also { it.refreshForRead() }
        }
        synchronized(sharedLock) {
            return sharedUnified ?: UnifiedMeasurements(helper.writableDatabase).also {
                it.refreshForRead()
                sharedUnified = it
            }
        }
    }

    override fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot =
        withHelper { helper ->
            prepareShared(helper)
            val unified = unifiedFor(helper)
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
        withHelper { helper ->
            prepareShared(helper)
            latestInSession(helper.readableDatabase, request.metric, request.notAfter)
        }

    /**
     * Typed variant using the existing repository page query on the same helper after the normal historical copy
     * and projection refresh. The existing reduced [read] query remains untouched. The page's snapshot version is
     * carried through as-is (currently null) and never fabricated.
     */
    override fun readTyped(request: FitHistorySeriesReadRequest): FitHistoryTypedWindowSnapshot =
        withHelper { helper ->
            prepareShared(helper)
            val unified = unifiedFor(helper)
            val series = request.series
            val startMs = request.start.toEpochMilli()
            val endMs = request.end.toEpochMilli()
            val paged = FitHistoryTypedPager.read(
                metric = series.metric,
                start = request.start,
                end = request.end,
                maxPoints = FitHistoryMapping.MAX_POINTS,
                pageLimit = FIT_TYPED_PAGE_LIMIT,
            ) { query ->
                repository.readHistoricalObservationPage(
                    helper.readableDatabase,
                    query.copy(source = HistoricalObservationSource.FIT)
                )
            }
            val (kinds, duplicates) = unified.bandSummaryCounts(series.metric, startMs, endMs)
            FitHistoryTypedWindowSnapshot(
                observations = paged.observations,
                available = unified.exists(MeasurementOrigin.BAND, series.metric),
                truncated = paged.truncated,
                newest = latestInSession(helper.readableDatabase, series.metric, newestCutoff()),
                kinds = kinds,
                duplicates = duplicates,
                snapshotVersion = paged.snapshotVersion,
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

    private companion object {
        const val FIT_TYPED_PAGE_LIMIT = 5_000
    }
}

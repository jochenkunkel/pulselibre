package de.pulselibre

import java.time.Instant

/** Strict bounded pager result; truncation is explicit, never silent data loss. */
data class FitHistoryPagedResult(
    val observations: List<HistoricalObservation>,
    val truncated: Boolean,
    val snapshotVersion: Long?,
)

/**
 * Strict page-contract validator for typed FIT history reads. It never hides malformed pages with a final distinctBy:
 * sorted strictly ascending unique rows, no overlap, rows inside [start,end), cursor must equal the last delivered row
 * and advance, empty pages cannot carry a cursor, snapshot version cannot change, page size cannot exceed the request
 * limit, and exceeding [maxPoints] is reported via [FitHistoryPagedResult.truncated].
 */
object FitHistoryTypedPager {
    private const val MAX_PAGES = 10_000

    fun read(
        metric: String,
        start: Instant,
        end: Instant,
        maxPoints: Int = 150_000,
        pageLimit: Int = 5_000,
        queryPage: (HistoricalObservationQuery) -> HistoricalObservationPage,
    ): FitHistoryPagedResult {
        require(metric.isNotBlank()) { "metric must not be blank" }
        require(maxPoints > 0) { "maxPoints must be positive" }
        require(pageLimit in 1..5_000) { "pageLimit must be within 1..5000" }
        if (!start.isBefore(end)) return FitHistoryPagedResult(emptyList(), truncated = false, snapshotVersion = null)
        val startMs = start.toEpochMilli()
        val endMs = end.toEpochMilli()
        val out = ArrayList<HistoricalObservation>()
        var after: HistoricalObservationQuery.Cursor? = null
        var previousRowKey: HistoricalObservationQuery.Cursor? = null
        var snapshotInitialized = false
        var expectedSnapshot: Long? = null
        var pages = 0
        var truncated = false
        while (true) {
            if (pages >= MAX_PAGES) throw IllegalStateException("Typed FIT pagination exceeded MAX_PAGES")
            val remaining = maxPoints + 1 - out.size
            if (remaining <= 0) {
                truncated = true
                break
            }
            val limit = minOf(pageLimit, remaining)
            val page = queryPage(HistoricalObservationQuery(
                startInclusive = start,
                endExclusive = end,
                metric = metric,
                limit = limit,
                after = after,
            ))
            pages++
            if (!snapshotInitialized) {
                snapshotInitialized = true
                expectedSnapshot = page.snapshotVersion
            } else if (page.snapshotVersion != expectedSnapshot) {
                throw IllegalStateException(
                    "Snapshot version changed during typed FIT pagination: expected=$expectedSnapshot actual=${page.snapshotVersion}"
                )
            }
            val rows = page.observations
            if (rows.size > limit) {
                throw IllegalStateException("Typed FIT page returned ${rows.size} rows, over requested limit=$limit")
            }
            if (rows.isEmpty()) {
                if (page.next != null) throw IllegalStateException("Empty typed FIT page returned with a non-null cursor")
                break
            }
            for (row in rows) {
                if (row.metric != metric) throw IllegalStateException("Typed FIT page returned a row for another metric")
                val at = row.measuredAt.toEpochMilli()
                if (at < 0L || at < startMs || at >= endMs) {
                    throw IllegalStateException("Typed FIT page returned a row outside requested time bounds")
                }
                val key = HistoricalObservationQuery.Cursor(at, row.deviceId, row.metric, row.sampleId)
                val previous = previousRowKey
                if (previous != null && compare(key, previous) <= 0) {
                    throw IllegalStateException("Typed FIT page returned unsorted, duplicate or overlapping rows")
                }
                if (previous == null && after != null && compare(key, after) <= 0) {
                    throw IllegalStateException("Typed FIT page did not start after the requested cursor")
                }
                previousRowKey = key
                if (out.size >= maxPoints) {
                    truncated = true
                    // Continue validating this page's remaining rows before stopping.
                    continue
                }
                out += row
            }
            val next = page.next
            if (next != null) {
                val last = previousRowKey ?: throw IllegalStateException("Typed FIT cursor without a delivered row")
                if (compare(next, last) != 0) {
                    throw IllegalStateException("Typed FIT cursor does not point to the last delivered row")
                }
                if (after != null && compare(next, after) <= 0) {
                    throw IllegalStateException("Typed FIT cursor did not advance")
                }
            }
            if (truncated) break
            if (next == null) break
            if (out.size >= maxPoints) {
                truncated = true
                break
            }
            after = next
        }
        return FitHistoryPagedResult(out, truncated, expectedSnapshot)
    }

    private fun compare(a: HistoricalObservationQuery.Cursor, b: HistoricalObservationQuery.Cursor): Int =
        compareValuesBy(a, b, { it.measuredAtEpochMillis }, { it.deviceId }, { it.metric }, { it.sampleId })
}

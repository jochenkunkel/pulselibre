package de.pulselibre

import java.time.Instant

data class FitHistorySeriesReadRequest(
    val series: BandSeries,
    val start: Instant,
    val end: Instant
)

data class FitHistoryLatestRequest(
    val metric: String,
    val notAfter: Instant
)

data class FitHistoryWindowSnapshot(
    val rows: List<ProjectionPoint>,
    val available: Boolean,
    val truncated: Boolean,
    val newest: Instant?,
    val kinds: Map<BandRecordKind, Int>,
    val duplicates: Int
)

/** Typed read boundary for FIT history series, summary metadata and newest-measurement lookup. */
interface FitHistoryReadPort {
    fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot
    fun latest(request: FitHistoryLatestRequest): Instant?
}

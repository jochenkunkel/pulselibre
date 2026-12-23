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

/** Reduced chart snapshot retained for existing UI/dialog callers; metadata-poor by design. */
data class FitHistoryWindowSnapshot(
    val rows: List<ProjectionPoint>,
    val available: Boolean,
    val truncated: Boolean,
    val newest: Instant?,
    val kinds: Map<BandRecordKind, Int>,
    val duplicates: Int
)

/** Explicit completeness of a typed FIT window without inventing a pinned snapshot version. */
enum class FitHistoryWindowCompleteness {
    /** No band/FIT row exists for this series at all. */
    UNAVAILABLE,
    /** Bounded rows returned all available rows for the window, but no storage-pinned snapshot is guaranteed. */
    COMPLETE_UNPINNED,
    /** More rows exist beyond the bounded window read (read again/narrow the window). */
    TRUNCATED,
}

/**
 * Typed FIT history read preserving the canonical observation identity and provenance that [ProjectionPoint]
 * intentionally drops. It uses the existing [HistoricalObservation] contract: deviceId, sampleId, receivedAt,
 * source file/ordinal/message/field, quality, decoder version and timestamp origin are carried only as stored;
 * absent values stay null/unknown and no vendor metadata or pinned snapshot version is fabricated.
 */
data class FitHistoryTypedWindowSnapshot(
    val observations: List<HistoricalObservation>,
    val available: Boolean,
    val truncated: Boolean,
    val newest: Instant?,
    val kinds: Map<BandRecordKind, Int>,
    val duplicates: Int,
    /** Null when storage did not provide a durable projection snapshot version; never a synthetic value. */
    val snapshotVersion: Long? = null,
) {
    /** Reduced chart rows derived only for compatibility; consumers needing metadata use [observations]. */
    val rows: List<ProjectionPoint>
        get() = observations.map { ProjectionPoint(it.measuredAt.toEpochMilli(), it.value, it.unit) }

    val completeness: FitHistoryWindowCompleteness
        get() = when {
            !available -> FitHistoryWindowCompleteness.UNAVAILABLE
            truncated -> FitHistoryWindowCompleteness.TRUNCATED
            else -> FitHistoryWindowCompleteness.COMPLETE_UNPINNED
        }
}

/** Typed read boundary for FIT history series, summary metadata and newest-measurement lookup. */
interface FitHistoryReadPort {
    fun read(request: FitHistorySeriesReadRequest): FitHistoryWindowSnapshot
    fun latest(request: FitHistoryLatestRequest): Instant?

    /**
     * Typed variant preserving observation identity/provenance. Default keeps existing fake/secondary adapters
     * source-compatible; real adapters implement it explicitly. Unsupported adapters must not fabricate rows.
     */
    fun readTyped(request: FitHistorySeriesReadRequest): FitHistoryTypedWindowSnapshot =
        throw UnsupportedOperationException("FitHistoryReadPort does not provide typed observations")
}

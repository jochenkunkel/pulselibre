package de.pulselibre

/** Typed request passed from the science UI to its existing storage-backed reader. */
internal data class ScienceDashboardReadRequest(
    val startMs: Long,
    val endMs: Long,
    val specs: List<ScienceSeriesSpec>,
    val isCurrent: () -> Boolean
)

/** Dashboard read boundary; the UI has no database or repository implementation dependency. */
internal fun interface ScienceDashboardReadPort {
    fun read(request: ScienceDashboardReadRequest): ScienceDashboardReadResult
}

internal data class ScienceDashboardReadResult(
    val inventory: CaptureInventory,
    /** Null denotes the existing dashboard error state; a present map is a complete read for this range. */
    val series: Map<String, SeriesData>?
)

internal fun HistoricalObservationRepository.scienceDashboardReadPort(): ScienceDashboardReadPort =
    ScienceDashboardReadPort { request ->
        readScienceDashboard(
            startMs = request.startMs,
            endMs = request.endMs,
            specs = request.specs,
            isCurrent = request.isCurrent
        )
    }

package de.pulselibre

import android.content.Context

/** One row of the unified projection for an HRV summary metric. */
internal data class HrvProjectionRow(
    val metric: String,
    val measuredAtMs: Long,
    val value: Double
)

/** Half-open window and metrics for the HRV summary projection fallback. */
internal data class HrvSummaryProjectionReadRequest(
    val fromMs: Long,
    val toMs: Long,
    val metrics: Set<String>
)

internal fun interface HrvSummaryProjectionReadPort {
    fun read(request: HrvSummaryProjectionReadRequest): List<HrvProjectionRow>
}

/**
 * SQLite adapter preserving the HRV summary fallback: historical store copy, one `refreshForRead()` attempt and the
 * existing `UnifiedMeasurements.seriesRows` query without an origin filter, ordered by measurement time.
 */
internal class DatabaseHrvSummaryProjectionReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val refreshProjection: (UnifiedMeasurements) -> Unit = { it.refreshForRead() }
) : HrvSummaryProjectionReadPort {
    override fun read(request: HrvSummaryProjectionReadRequest): List<HrvProjectionRow> =
        helperFactory(context).use { db ->
            db.ensureHistoricalStoreCopied()
            val unified = UnifiedMeasurements(db.writableDatabase)
            refreshProjection(unified)
            unified.seriesRows(request.metrics, request.fromMs, request.toMs)
                .map { (metric, measuredAtMs, value) -> HrvProjectionRow(metric, measuredAtMs, value) }
        }
}

package de.pulselibre

import android.content.Context

/** Half-open band projection window `[startMs, endMs)` and the metrics to read from it. */
internal data class BandProjectionReadRequest(
    val startMs: Long,
    val endMs: Long,
    val metrics: Set<String>
)

/** One series per requested metric; a requested metric without rows maps to an empty list. */
internal fun interface BandProjectionReadPort {
    fun read(request: BandProjectionReadRequest): Map<String, List<Pair<Long, Double>>>
}

/** Preserves the existing fallback behavior: an unreadable band projection yields null. */
internal fun readBandProjectionOrNull(
    port: BandProjectionReadPort,
    request: BandProjectionReadRequest
): Map<String, List<Pair<Long, Double>>>? = try {
    port.read(request)
} catch (_: Exception) { null }

/**
 * Adapter for the existing `UnifiedMeasurements.points` band projection; one query per metric with the same
 * half-open bounds, ordering and duplicate flag, no additional refresh or schema work.
 */
internal class DatabaseBandProjectionReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val queryObserver: () -> Unit = {}
) : BandProjectionReadPort {
    override fun read(request: BandProjectionReadRequest): Map<String, List<Pair<Long, Double>>> {
        if (request.metrics.isEmpty()) return emptyMap()
        return helperFactory(context).use { db ->
            queryObserver()
            val unified = UnifiedMeasurements(db.writableDatabase)
            request.metrics.associateWith { metric ->
                unified.points(MeasurementOrigin.BAND, metric, request.startMs, request.endMs)
                    .map { point -> point.measuredAtMs to point.value }
            }
        }
    }
}

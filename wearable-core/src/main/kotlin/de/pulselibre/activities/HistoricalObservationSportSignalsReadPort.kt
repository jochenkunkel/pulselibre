package de.pulselibre.activities

import de.pulselibre.HistoricalObservationQuery
import de.pulselibre.HistoricalObservationQueryPort
import de.pulselibre.ProjectionPoint
import java.time.Instant

/**
 * Vendor-neutral sport signal read adapter over the canonical [HistoricalObservationQueryPort].
 * Unlike the legacy CIRQA adapter it does not read CIRQA event JSON, service IDs, LIVE/BAND tables or FIT
 * decoders: it reads the same canonical observations (any device or one device) and applies only the generic
 * signal contract (including the existing ±60 s steps query extension). Values remain as stored; missing metrics
 * stay empty and no provenance/quality metadata is invented.
 */
class HistoricalObservationSportSignalsReadPort(
    private val observations: HistoricalObservationQueryPort,
    private val deviceId: String? = null,
    private val pageLimit: Int = 1_000,
) : SportRecognitionSignalsReadPort {
    override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals =
        SportRecognitionSignals(
            heartRate = readMetric("heart_rate", request.startMs, request.endMs),
            speed = readMetric("speed", request.startMs, request.endMs),
            steps = readMetric("steps", request.startMs - 60_000L, request.endMs + 60_000L),
        )

    private fun readMetric(metric: String, startMs: Long, endMs: Long): List<ProjectionPoint> {
        if (endMs <= startMs) return emptyList()
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(endMs)
        val out = ArrayList<ProjectionPoint>()
        var after: HistoricalObservationQuery.Cursor? = null
        do {
            val page = observations.read(HistoricalObservationQuery(
                startInclusive = start,
                endExclusive = end,
                metric = metric,
                deviceId = deviceId,
                limit = pageLimit,
                after = after,
            ))
            for (observation in page.observations) {
                if (observation.metric == metric) {
                    out += ProjectionPoint(observation.measuredAt.toEpochMilli(), observation.value, observation.unit)
                }
            }
            if (page.observations.isEmpty()) break
            after = page.next
        } while (after != null)
        return out
    }
}

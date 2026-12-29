package de.pulselibre.positiontracking

import android.content.Context

/** Reads the nearby health series included in an explicitly exported position track. */
internal class PositionTrackHealthReader(
    private val readPort: PositionTrackHealthReadPort
) {
    constructor(context: Context) : this(PositionTrackHealthReadPort { request ->
        de.pulselibre.activities.ActivityRepository.health(context, request)
    })

    fun read(session: PositionSession): Map<String, List<Pair<Long, Double>>> = try {
        val from = session.startMs - 60_000L
        val to = (session.endMs ?: System.currentTimeMillis()) + 60_000L
        PositionTrackHealthProjector.project(readPort.read(PositionTrackHealthReadRequest(from, to)))
    } catch (_: Exception) {
        emptyMap()
    }
}

internal object PositionTrackHealthProjector {
    fun project(rows: List<PositionTrackHealthSample>): Map<String, List<Pair<Long, Double>>> {
        val uniqueRows = rows.distinctBy {
            Triple(if (it.metric.startsWith("spo2")) "s" else "h", it.measuredAtMs, it.value)
        }
        return mapOf(
            "heartRateBpm" to uniqueRows.filter { it.metric == "bpm" || it.metric == "heart_rate" }
                .filter { it.value in 1.0..240.0 }.map { it.measuredAtMs to it.value },
            "spo2Percent" to uniqueRows.filter { it.metric == "spo2_percent" || it.metric == "spo2" }
                .filter { it.value in 50.0..100.0 }.map { it.measuredAtMs to it.value }
        ).mapValues { (_, values) -> values.sortedBy { it.first } }.filterValues { it.isNotEmpty() }
    }
}

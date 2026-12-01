package de.pulselibre.datenaggregation

import java.time.Instant
import java.time.ZoneId
import java.time.LocalDate

data class Sample(val time: Instant, val value: Double) {
    init { require(value.isFinite()) }
}

data class Bucket(
    val start: Instant,
    val end: Instant,
    val count: Long,
    val sum: Double,
    val minimum: Double,
    val maximum: Double,
    val lastTime: Instant,
    val lastValue: Double
) {
    val mean: Double get() = sum / count
}

/**
 * Pure calculation core. Caller must group by source/device/metric/unit and filter
 * semantic gauge metrics before invoking this method. No database or Android dependency.
 * Never persist incomplete buckets; caller supplies the observation watermark.
 */
object AggregationEngine {
    fun aggregate(
        samples: List<Sample>,
        resolution: Resolution,
        zone: ZoneId,
        watermark: Instant
    ): List<Bucket> = grouped(samples, resolution, zone)
        .filterKeys { (_, end) -> !end.isAfter(watermark) }
        .map { (bounds, values) ->
            val last = values.maxWith(compareBy<Sample> { it.time }.thenBy { it.value })
            Bucket(bounds.first, bounds.second, values.size.toLong(),
                values.sumOf { it.value }, values.minOf { it.value },
                values.maxOf { it.value }, last.time, last.value)
        }.sortedBy { it.start }

    /**
     * Cumulative counters must not be averaged or summed as if they were gauges.
     * Their bucket's last reading is the meaningful counter snapshot.
     */
    fun counterSnapshots(
        samples: List<Sample>,
        resolution: Resolution,
        zone: ZoneId,
        watermark: Instant
    ): List<Sample> = grouped(samples, resolution, zone)
        .filterKeys { (_, end) -> !end.isAfter(watermark) }
        .values.map { values -> values.maxWith(compareBy<Sample> { it.time }.thenBy { it.value }) }
        .sortedBy { it.time }

    private fun grouped(samples: List<Sample>, resolution: Resolution, zone: ZoneId):
        Map<Pair<Instant, Instant>, List<Sample>> {
        val cache = mutableMapOf<LocalDate, List<Instant>>()
        return samples.groupBy { sample ->
            val day = sample.time.atZone(zone).toLocalDate()
            boundsIn(sample.time, cache.getOrPut(day) { boundaries(day, resolution, zone) })
        }
    }

    fun bounds(time: Instant, resolution: Resolution, zone: ZoneId): Pair<Instant, Instant> =
        boundsIn(time, boundaries(time.atZone(zone).toLocalDate(), resolution, zone))

    private fun boundsIn(time: Instant, boundaries: List<Instant>): Pair<Instant, Instant> {
        val found = boundaries.binarySearch(time)
        val index = if (found >= 0) found else -found - 2
        return boundaries[index] to boundaries[index + 1]
    }

    // Enumerate actual instants, not ambiguous local offsets. An overlap yields
    // two boundaries per repeated wall-clock tick; a gap yields none.
    private fun boundaries(day: LocalDate, resolution: Resolution, zone: ZoneId): List<Instant> {
        val start = day.atStartOfDay(zone).toInstant()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant()
        if (resolution == Resolution.DAY) return listOf(start, end)
        val ticks = sortedSetOf(start, end)
        for (minute in 0 until 1440 step resolution.minutes) {
            val wall = day.atStartOfDay().plusMinutes(minute.toLong())
            for (offset in zone.rules.getValidOffsets(wall)) {
                val instant = wall.atOffset(offset).toInstant()
                if (instant >= start && instant < end) ticks.add(instant)
            }
        }
        return ticks.toList()
    }
}

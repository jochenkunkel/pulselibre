package de.pulselibre.datenaggregation

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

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
    ): List<Bucket> = samples.groupBy { bounds(it.time, resolution, zone) }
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
    ): List<Sample> = samples.groupBy { bounds(it.time, resolution, zone) }
        .filterKeys { (_, end) -> !end.isAfter(watermark) }
        .values.map { values -> values.maxWith(compareBy<Sample> { it.time }.thenBy { it.value }) }
        .sortedBy { it.time }

    fun bounds(time: Instant, resolution: Resolution, zone: ZoneId): Pair<Instant, Instant> {
        val local = time.atZone(zone)
        if (resolution == Resolution.DAY) {
            val day = local.toLocalDate()
            return day.atStartOfDay(zone).toInstant() to day.plusDays(1).atStartOfDay(zone).toInstant()
        }
        // Local wall-clock buckets; resolve overlap using the actual instant's offset,
        // so repeated DST hours remain separate rather than silently mixing measurements.
        val minute = resolution.minutes
        val floored = local.truncatedTo(ChronoUnit.MINUTES)
            .minusMinutes((local.hour * 60L + local.minute) % minute)
        val start = floored.toInstant()
        val end = start.plusSeconds(minute * 60L)
        return start to end
    }
}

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
        // Floor wall-clock fields rather than subtracting elapsed minutes.
        // ZonedDateTime.minusMinutes crosses DST overlaps on the instant
        // timeline, which can move a 3-hour bucket into the wrong local hour.
        val flooredLocal = local.toLocalDateTime().truncatedTo(ChronoUnit.MINUTES)
            .minusMinutes((local.hour * 60L + local.minute) % minute)
        val startOffsets = zone.rules.getValidOffsets(flooredLocal)
        val floored = if (startOffsets.contains(local.offset)) {
            java.time.ZonedDateTime.ofLocal(flooredLocal, zone, local.offset)
        } else {
            flooredLocal.atZone(zone)
        }
        val start = floored.toInstant()
        // Resolve the end by local wall-clock time. A fixed elapsed duration
        // incorrectly makes the 00:00–03:00 bucket four hours on fall-back
        // days and misaligns the following bucket on spring-forward days.
        // For repeated local hours, retain the original offset whenever valid.
        val nextLocal = floored.toLocalDateTime().plusMinutes(minute.toLong())
        val validOffsets = zone.rules.getValidOffsets(nextLocal)
        val preferred = if (validOffsets.contains(floored.offset)) floored.offset else validOffsets.firstOrNull()
        val end = if (preferred != null) {
            nextLocal.atOffset(preferred).toInstant()
        } else {
            nextLocal.atZone(zone).toInstant()
        }
        // A transition can make an end instant non-increasing. In that case
        // use the first later valid boundary rather than creating an invalid bucket.
        val safeEnd = if (end.isAfter(start)) end else
            validOffsets.map { nextLocal.atOffset(it).toInstant() }
                .filter { it.isAfter(start) }.minOrNull() ?: start.plusSeconds(minute * 60L)
        return start to safeEnd
    }
}

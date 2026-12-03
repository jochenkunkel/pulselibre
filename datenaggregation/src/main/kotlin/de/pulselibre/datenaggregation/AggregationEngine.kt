package de.pulselibre.datenaggregation

import java.time.Instant
import java.time.ZoneId
import java.time.LocalDate

data class Sample(val time: Instant, val value: Double, val tieBreaker: String = "") {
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
    val lastValue: Double,
    /** Earliest sample timestamp, retained for adapters that persist first_ms. */
    val firstTime: Instant = lastTime
) {
    val mean: Double get() = sum / count
}

/**
 * Pure calculation core. Caller must group by source/device/metric/unit and filter
 * semantic gauge metrics before invoking this method. No database or Android dependency.
 * Never persist incomplete buckets; caller supplies the observation watermark.
 */
object AggregationEngine {
    /** A coarser bucket can replace finer stored buckets only if every stored
     * statistic is preserved. Empty intervals are allowed; overlaps are not. */
    fun coversExactly(parent: Bucket, children: List<Bucket>): Boolean {
        if (children.isEmpty() || parent.count <= 0L) return false
        val ordered = children.sortedBy { it.start }
        if (ordered.any { it.count <= 0L || it.start < parent.start || it.end > parent.end ||
                it.start >= it.end || it.lastTime < it.start || it.lastTime >= it.end }) return false
        if (ordered.zipWithNext().any { (a,b) -> a.end > b.start }) return false
        val count = try { ordered.fold(0L) { total, part -> Math.addExact(total, part.count) } }
            catch (_: ArithmeticException) { return false }
        if (count != parent.count) return false
        val sum = ordered.sumOf { it.sum }
        if (!sum.isFinite() || !parent.sum.isFinite() ||
            kotlin.math.abs(sum - parent.sum) > 1e-9 * maxOf(1.0, kotlin.math.abs(parent.sum))) return false
        val last = ordered.maxBy { it.lastTime }
        return ordered.minOf { it.minimum } == parent.minimum && ordered.maxOf { it.maximum } == parent.maximum &&
            last.lastTime == parent.lastTime && last.lastValue == parent.lastValue
    }
    fun aggregate(
        samples: List<Sample>,
        resolution: Resolution,
        zone: ZoneId,
        watermark: Instant
    ): List<Bucket> = grouped(samples, resolution, zone)
        .filterKeys { (_, end) -> !end.isAfter(watermark) }
        .map { (bounds, values) ->
            val ordered = values.sortedWith(sampleOrder)
            val first = ordered.first()
            val last = ordered.last()
            Bucket(bounds.first, bounds.second, values.size.toLong(),
                ordered.sumOf { it.value }, values.minOf { it.value },
                values.maxOf { it.value }, last.time, last.value, first.time)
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
        .values.map { values -> values.maxWith(sampleOrder) }
        .sortedBy { it.time }

    private val sampleOrder = compareBy<Sample> { it.time }
        .thenBy { it.tieBreaker }
        .thenBy { it.value }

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

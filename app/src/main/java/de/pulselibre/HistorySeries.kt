package de.pulselibre

import java.time.Duration
import java.time.Instant

/** Rolling ranges use actual elapsed time, not inferred calendar-day/week summaries. */
enum class HistoryRange(val label: String, val duration: Duration) {
    DAY("24 Stunden", Duration.ofHours(24)),
    WEEK("7 Tage", Duration.ofDays(7)),
    MONTH("30 Tage", Duration.ofDays(30));

    fun startAt(end: Instant): Instant = end.minus(duration)

    /**
     * How many whole windows one can step back and still lie inside the cached horizon (30 days):
     * 24 h → 29, 7 d → 3, 30 d → 0.
     */
    fun maxOffset(horizon: Duration = Duration.ofDays(30)): Int =
        (horizon.toMillis() / duration.toMillis() - 1).toInt().coerceAtLeast(0)

    /**
     * Window offset that shows the window containing the start of local day [selected], clamped to what the cache holds.
     * 24 h: whole days back; 7 d: whole weeks back; 30 d: always 0.
     */
    fun offsetForDate(selected: java.time.LocalDate, today: java.time.LocalDate): Int {
        val days = java.time.temporal.ChronoUnit.DAYS.between(selected, today).coerceAtLeast(0)
        val windows = (days * 24L * 3600L * 1000L) / duration.toMillis()
        return windows.toInt().coerceIn(0, maxOffset())
    }

    /** End of the window shown [offset] windows before [now]. */
    fun windowEnd(now: Instant, offset: Int): Instant = now.minus(duration.multipliedBy(offset.toLong()))
}

/**
 * One stored observation. [receivedAt] is phone reception time for live readings; inside
 * [HistorySnapshot.fitHeartRate] it is the band's measurement time (see there). Series are never mixed.
 */
data class HistoryPoint(val receivedAt: Instant, val value: Int)

data class HistorySnapshot(
    val range: HistoryRange,
    val start: Instant,
    val end: Instant,
    val heartRate: List<HistoryPoint>,
    val oxygen: List<HistoryPoint>,
    /** Heart rate imported from band FIT files; its points carry the band's MEASUREMENT time, not phone reception (#334). */
    val fitHeartRate: List<HistoryPoint> = emptyList(),
    /** True when any FIT heart-rate observation exists at all, so the card can say "nothing in this window". */
    val fitAvailable: Boolean = false,
    /** True when reading the FIT series failed; the card then says so instead of "no data" (A6-29). */
    val fitReadFailed: Boolean = false,
    /** Newest band heart-rate measurement of any time, to explain an empty window. */
    val fitNewest: Instant? = null,
    /** Band values of the window per FIT message kind; an activity is never a normal all-day history. */
    val fitKinds: Map<BandRecordKind, Int> = emptyMap(),
    /** Band values of the window also in another FIT file; charts count them once (R1). */
    val fitDuplicates: Int = 0,
    /** Per day, origin and metric summary of everything in the window: live, imported and band data in one list. */
    val allData: List<UnifiedDaySummary> = emptyList(),
    /** #763: one series per [HistoryMetricCatalog] spec, live and band merged; null = not read (fall back to the fields above). */
    val unified: Map<String, List<HistoryPoint>>? = null,
    /** #810 step 5: before this time the window shows rollup means (single values were compacted); null = all raw. */
    val compactedBefore: Instant? = null,
    /** Bounded time/value histograms used by production history reads; null keeps compatibility with point fixtures. */
    val chartSeries: Map<String, HistoryChartSeries>? = null,
    /** Valid heart-rate source counts for compact charts, preserving the mixed-vs-band-only time-basis note. */
    val liveHeartRateCount: Int? = null,
    val fitHeartRateCount: Int? = null,
    /** Days whose single resting-pulse point is the last live value because the band gave no daily value. */
    val restingLiveDays: Int = 0,
    /** Explicit single canonical device when selected; null keeps the existing CIRQA/multi-source path. */
    val selectedDeviceId: String? = null,
    /** Transparent origin/quality note for a selected canonical device; no source is relabeled as FIT/BAND/LIVE. */
    val dataOriginNote: String? = null,
)

/** Fixed display resolutions sized to keep selected ranges readable on a phone chart. */
enum class HistoryResolution(
    val label: String,
    val duration: Duration,
    val majorTickEvery: Int
) {
    FIFTEEN_MINUTES("15 min", Duration.ofMinutes(15), 16),
    TWO_HOURS("2 Std.", Duration.ofHours(2), 2),
    ONE_HOUR("1 Std.", Duration.ofHours(1), 4),
    SIX_HOURS("6 Std.", Duration.ofHours(6), 4),
    ONE_DAY("1 Tag", Duration.ofDays(1), 5),
    /** 1 h buckets over seven days: 168 ticks, one label per day. */
    ONE_HOUR_WEEK("1 Std.", Duration.ofHours(1), 24);

    companion object {
        /** Keep the rendered series near 24–30 summaries for legibility on phone screens. */
        fun forRange(range: HistoryRange): HistoryResolution = when (range) {
            HistoryRange.DAY -> ONE_HOUR
            HistoryRange.WEEK -> SIX_HOURS
            HistoryRange.MONTH -> ONE_DAY
        }

        /**
         * Band (FIT) history is dense (up to 1 Hz), so it gets a finer grid than the sparse phone readings:
         * a single 6 h or 24 h bucket would hide most days with data behind one point.
         */
        fun forFitRange(range: HistoryRange): HistoryResolution = when (range) {
            HistoryRange.DAY -> FIFTEEN_MINUTES
            HistoryRange.WEEK -> ONE_HOUR_WEEK
            HistoryRange.MONTH -> SIX_HOURS
        }
    }
}

/** Actual observations summarized within one time bucket; empty buckets are omitted. */
data class HistoryBucket(
    val start: Instant,
    val end: Instant,
    val minimum: Int,
    val median: Double,
    val maximum: Int,
    val count: Int,
    val mean: Double = 0.0
)

/** Count of one displayed integer value inside a time slot. Values are rounded exactly as chart points are today. */
data class HistoryValueCount(val value: Int, val count: Int)

/** Compact chart data. It preserves exact displayed-value medians and distributions without retaining every sample. */
data class HistoryChartSeries(
    val count: Int,
    val buckets: List<HistoryBucket>,
    val valuesBySlot: List<List<HistoryValueCount>>
)

/** Converts SQL-grouped value frequencies into the same exact bucket statistics as [aggregateHistoryPoints]. */
internal object HistoryChartAggregation {
    data class CountRow(val metric: String, val slot: Int, val value: Int, val count: Int)

    /**
     * #859: a compacted bucket keeps its true minimum, maximum and weight in the chart. It contributes its min and max
     * once each and the remaining values at the level that restores the stored sum, so a 300-value bucket no longer
     * weighs like a single reading and its range is not collapsed onto its mean.
     */
    fun rollupRows(metric: String, slot: Int, count: Long, sum: Double, min: Double, max: Double): List<CountRow> {
        if (count <= 0L || !sum.isFinite() || !min.isFinite() || !max.isFinite()) return emptyList()
        val n = count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (n == 1) return listOf(CountRow(metric, slot, kotlin.math.round(sum).toInt(), 1))
        val low = kotlin.math.round(min).toInt()
        val high = kotlin.math.round(max).toInt()
        val rows = mutableListOf(CountRow(metric, slot, low, 1), CountRow(metric, slot, high, 1))
        if (n > 2) {
            val rest = ((sum * n / count) - min - max) / (n - 2)
            rows += CountRow(metric, slot, kotlin.math.round(rest.coerceIn(min, max)).toInt(), n - 2)
        }
        return rows
    }

    fun build(
        rows: List<CountRow>,
        start: Instant,
        end: Instant,
        resolution: HistoryResolution
    ): Map<String, HistoryChartSeries> {
        if (end <= start) return emptyMap()
        val spanMs = Duration.between(start, end).toMillis()
        val slotMs = resolution.duration.toMillis()
        val slotCount = ((spanMs + slotMs - 1L) / slotMs).coerceAtLeast(1L).toInt()
        val frequencies = HistoryMetricCatalog.SPECS.associate { spec ->
            spec.key to List(slotCount) { java.util.TreeMap<Int, Int>() }
        }
        for (row in rows) {
            if (row.slot !in 0 until slotCount || row.count <= 0) continue
            val spec = HistoryMetricCatalog.specFor(row.metric) ?: continue
            val counts = frequencies[spec.key]?.get(row.slot) ?: continue
            counts[row.value] = (counts[row.value] ?: 0) + row.count
        }
        return frequencies.mapNotNull { (key, slots) ->
            val valuesBySlot = slots.map { slot -> slot.map { HistoryValueCount(it.key, it.value) } }
            val buckets = valuesBySlot.mapIndexedNotNull { index, counts ->
                val count = counts.sumOf { it.count }
                if (count == 0) return@mapIndexedNotNull null
                val firstRank = (count - 1) / 2
                val secondRank = count / 2
                var cumulative = 0
                var firstMedian: Int? = null
                var secondMedian: Int? = null
                var sum = 0L
                for (item in counts) {
                    sum += item.value.toLong() * item.count
                    val next = cumulative + item.count
                    if (firstMedian == null && firstRank < next) firstMedian = item.value
                    if (secondMedian == null && secondRank < next) secondMedian = item.value
                    cumulative = next
                }
                val bucketStart = start.plusMillis(index.toLong() * slotMs)
                val bucketEnd = minOf(end, bucketStart.plusMillis(slotMs))
                HistoryBucket(bucketStart, bucketEnd, counts.first().value,
                    ((firstMedian ?: counts.first().value).toDouble() + (secondMedian ?: counts.last().value)) / 2.0,
                    counts.last().value, count, sum.toDouble() / count)
            }
            val total = buckets.sumOf { it.count }
            if (total == 0) null else key to HistoryChartSeries(total, buckets, valuesBySlot)
        }.toMap()
    }
}

/**
 * Groups in-range stored reception snapshots into fixed elapsed-time windows.
 * Median and min/max are calculated only from observations in each bucket; missing
 * windows are not filled, and no value is interpolated between buckets.
 */
fun aggregateHistoryPoints(
    points: List<HistoryPoint>,
    start: Instant,
    end: Instant,
    resolution: HistoryResolution
): List<HistoryBucket> {
    if (end <= start) return emptyList()
    val windowMillis = Duration.between(start, end).toMillis()
    if (windowMillis <= 0L) return emptyList()
    val bucketMillis = resolution.duration.toMillis()
    val bucketCount = ((windowMillis + bucketMillis - 1L) / bucketMillis).coerceAtLeast(1L)
    val grouped = sortedMapOf<Long, MutableList<Int>>()
    points.forEach { point ->
        if (point.receivedAt < start || point.receivedAt > end) return@forEach
        val offset = Duration.between(start, point.receivedAt).toMillis()
        val index = if (point.receivedAt == end) bucketCount - 1L
            else (offset / bucketMillis).coerceIn(0L, bucketCount - 1L)
        grouped.getOrPut(index) { mutableListOf() }.add(point.value)
    }
    return grouped.map { (index, values) ->
        val sorted = values.sorted()
        val first = (sorted.size - 1) / 2
        val middle = if (sorted.size % 2 == 1) sorted[first].toDouble()
            else (sorted[first].toDouble() + sorted[first + 1].toDouble()) / 2.0
        val bucketStart = start.plusMillis(index * bucketMillis)
        val bucketEnd = minOf(end, bucketStart.plusMillis(bucketMillis))
        HistoryBucket(bucketStart, bucketEnd, sorted.first(), middle, sorted.last(), sorted.size, sorted.sumOf { it.toLong() }.toDouble() / sorted.size)
    }
}

/** Plot position only; values outside the selected time range are excluded. */
fun historyTimeFraction(time: Instant, start: Instant, end: Instant): Float? {
    if (end <= start || time < start || time > end) return null
    val span = Duration.between(start, end).toMillis()
    if (span <= 0L) return null
    return (Duration.between(start, time).toMillis().toDouble() / span).toFloat().coerceIn(0f, 1f)
}

/** Vertical chart range chosen from the observed data; labels land on round numbers, values are never altered. */
data class AxisScale(val minimum: Int, val maximum: Int) {
    val span: Int get() = maximum - minimum

    companion object {
        private val STEPS = intArrayOf(1, 2, 5, 10, 20, 25, 50, 100, 200)

        /**
         * Smallest range containing [dataMin]..[dataMax] with a little margin, at least [minSpan] wide,
         * clamped to [hardMin]..[hardMax], divisible into 4 equal intervals of a round step.
         */
        fun forData(dataMin: Int, dataMax: Int, hardMin: Int, hardMax: Int, minSpan: Int): AxisScale {
            require(hardMax > hardMin && minSpan in 4..(hardMax - hardMin))
            val lo = dataMin.coerceIn(hardMin, hardMax)
            val hi = dataMax.coerceIn(hardMin, hardMax)
            val margin = maxOf(1, (hi - lo) / 10)
            var wantedMin = (lo - margin).coerceAtLeast(hardMin)
            var wantedMax = (hi + margin).coerceAtMost(hardMax)
            if (wantedMax - wantedMin < minSpan) {
                val extra = minSpan - (wantedMax - wantedMin)
                wantedMin = (wantedMin - extra / 2).coerceAtLeast(hardMin)
                wantedMax = (wantedMin + minSpan).coerceAtMost(hardMax)
                wantedMin = (wantedMax - minSpan).coerceAtLeast(hardMin)
            }
            val needed = wantedMax - wantedMin
            val step = STEPS.firstOrNull { it * 4 >= needed } ?: STEPS.last()
            var min = Math.floorDiv(wantedMin, step) * step
            var max = min + step * 4
            while (max < wantedMax) { min += step; max += step }   // shift up until the data fits
            if (max > hardMax) { max = hardMax; min = (max - step * 4).coerceAtLeast(hardMin) }
            if (min < hardMin) { min = hardMin; max = (min + step * 4).coerceAtMost(hardMax) }
            return AxisScale(min, max)
        }
    }
}

/**
 * Composable aggregate of a time bucket (#79): min, max, sum and count combine exactly; the mean is always sum/count,
 * never an unweighted mean of partial means. The median is *not* composable and is deliberately absent here.
 */
data class BucketStats(val minimum: Long, val maximum: Long, val sum: Long, val count: Int) {
    init { require(count > 0) }
    val mean: Double get() = sum.toDouble() / count

    operator fun plus(other: BucketStats) = BucketStats(
        minOf(minimum, other.minimum), maxOf(maximum, other.maximum), sum + other.sum, count + other.count)

    companion object {
        fun of(values: List<Int>): BucketStats? =
            if (values.isEmpty()) null else BucketStats(values.min().toLong(), values.max().toLong(), values.sumOf { it.toLong() }, values.size)

        /** Empty input stays empty (no invented bucket). */
        fun combine(parts: List<BucketStats>): BucketStats? = parts.reduceOrNull { a, b -> a + b }
    }
}

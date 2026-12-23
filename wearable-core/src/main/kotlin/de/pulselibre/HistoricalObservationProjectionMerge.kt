package de.pulselibre

/** Adds raw SQL buckets and already selected rollup buckets without averaging averages (pure merge). */
fun mergeProjectionBuckets(
    raw: List<HistoricalObservationProjectionBucket>,
    compacted: List<HistoricalObservationProjectionBucket>
): List<HistoricalObservationProjectionBucket> {
    data class Aggregate(var count: Long, var sum: Double, var minimum: Double, var maximum: Double) {
        fun add(next: HistoricalObservationProjectionBucket) {
            count += next.count
            sum += next.sum
            minimum = minOf(minimum, next.minimum)
            maximum = maxOf(maximum, next.maximum)
        }
    }
    val buckets = java.util.TreeMap<Long, Aggregate>()
    (raw + compacted).forEach { bucket ->
        if (bucket.count <= 0) return@forEach
        buckets.getOrPut(bucket.index) {
            Aggregate(0, 0.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        }.add(bucket)
    }
    return buckets.map { (index, value) ->
        HistoricalObservationProjectionBucket(index, value.count, value.sum, value.minimum, value.maximum)
    }
}

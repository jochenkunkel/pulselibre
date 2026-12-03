package de.pulselibre.datenaggregation

import java.time.Instant

/** A stored rollup candidate with the series identity and resolution supplied by its adapter. */
data class DisplayCandidate(
    /** Opaque adapter identity returned unchanged to the adapter. */
    val id: String,
    val seriesKey: String,
    val resolution: Resolution,
    val bucket: Bucket
)

/**
 * Pure query policy for selecting the finest stored resolution that completely
 * represents each interval. Fine data replace a coarse bucket only when exact
 * statistics and non-overlapping coverage are proven by [AggregationEngine].
 */
object ResolutionSelector {
    /**
     * Select candidates intersecting `[from, until)`, wholly before [rawCutoff],
     * and refine coarser rows only when a finer tier exactly covers them.
     * Candidates in different series are never compared or combined.
     */
    fun selectFinestComplete(
        candidates: List<DisplayCandidate>,
        from: Instant,
        until: Instant,
        rawCutoff: Instant = until
    ): List<DisplayCandidate> {
        require(from <= until)
        require(candidates.all { it.id.isNotBlank() } && candidates.map { it.id }.distinct().size == candidates.size) {
            "Display candidate IDs must be nonblank and unique"
        }
        val result = mutableListOf<DisplayCandidate>()
        for (series in candidates.groupBy { it.seriesKey }.values) {
            val ordered = series.filter {
                it.bucket.end <= rawCutoff && it.bucket.end > from && it.bucket.start < until
            }.sortedWith(compareByDescending<DisplayCandidate> { rank(it.resolution) }
                .thenBy { it.bucket.start })

            fun refine(parent: DisplayCandidate): List<DisplayCandidate> {
                val inner = ordered.filter {
                    rank(it.resolution) < rank(parent.resolution) &&
                        it.bucket.start >= parent.bucket.start && it.bucket.end <= parent.bucket.end
                }
                for (tier in inner.map { it.resolution.minutes }.distinct().sorted()) {
                    val parts = inner.filter { it.resolution.minutes == tier }
                        .sortedBy { it.bucket.start }
                    if (!AggregationEngine.coversExactly(parent.bucket, parts.map { it.bucket })) continue
                    return parts.flatMap(::refine)
                }
                return listOf(parent)
            }

            val anchors = mutableListOf<DisplayCandidate>()
            for (candidate in ordered) {
                if (anchors.none { overlaps(candidate.bucket, it.bucket) }) anchors += candidate
            }
            result += anchors.flatMap(::refine)
        }
        return result.sortedWith(compareBy<DisplayCandidate> { it.bucket.start }
            .thenBy { it.seriesKey }.thenBy { rank(it.resolution) })
    }

    private fun rank(resolution: Resolution): Int =
        if (resolution == Resolution.DAY) 1440 else resolution.minutes

    private fun overlaps(a: Bucket, b: Bucket): Boolean = a.start < b.end && b.start < a.end
}

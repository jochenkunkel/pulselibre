package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScienceSeriesCompactedTest {
    private fun bucket(index: Long, count: Long, sum: Double, min: Double, max: Double) =
        HistoricalObservationProjectionBucket(index, count, sum, min, max)

    @Test fun compactedPeriodFillsTheAnalysisInsteadOfAGap() {
        val buckets = mergeProjectionBuckets(emptyList(), listOf(bucket(20, 3_600, 3_600 * 70.0, 50.0, 140.0)))
        val only = buckets.single()
        assertEquals(3_600L, only.count)
        assertEquals(70.0, only.sum / only.count, 1e-9)
        assertEquals(50.0, only.minimum, 0.0)
        assertEquals(140.0, only.maximum, 0.0)
        assertEquals(20L, only.index)
    }

    @Test fun compactedValuesAreWeightedWithRawValuesOfTheSameBucket() {
        val buckets = mergeProjectionBuckets(
            raw = listOf(bucket(0, 1, 100.0, 100.0, 100.0)),
            compacted = listOf(bucket(0, 299, 299 * 60.0, 55.0, 65.0))
        )
        val combined = buckets.single()
        assertEquals(300L, combined.count)
        assertEquals((299 * 60.0 + 100) / 300, combined.sum / combined.count, 1e-9)
        assertEquals(55.0, combined.minimum, 0.0)
        assertEquals(100.0, combined.maximum, 0.0)
    }

    @Test fun nonpositiveCountsAreIgnoredAndSeparateBucketsStaySeparate() {
        val buckets = mergeProjectionBuckets(
            raw = listOf(bucket(0, 1, 100.0, 100.0, 100.0)),
            compacted = listOf(bucket(0, 0, 0.0, 0.0, 0.0), bucket(1, 2, 120.0, 50.0, 70.0))
        )
        assertEquals(2, buckets.size)
        assertEquals(1L, buckets[0].count)
        assertEquals(2L, buckets[1].count)
        assertTrue(buckets[1].sum / buckets[1].count < buckets[0].sum / buckets[0].count)
    }
}

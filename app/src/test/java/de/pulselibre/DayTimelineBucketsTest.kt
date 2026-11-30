package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** #812 3: mean per bucket from the single values; unequal buckets, empty buckets left out. */
class DayTimelineBucketsTest {
    private val t0 = Instant.parse("2026-11-29T23:00:00Z")
    private fun obs(min: Long, v: Long) = DayObservation(t0.plusSeconds(min * 60), v)

    @Test fun meansAreWeightedBySingleValuesAndEmptyBucketsAreMissing() {
        val b = DayTimeline.buckets(listOf(obs(0, 60), obs(1, 70), obs(2, 80), obs(4, 100), obs(12, 50)), t0, Duration.ofMinutes(5))
        assertEquals(2, b.size)                  // 0–5 and 10–15; 5–10 has no value
        assertEquals(77.5, b[0].mean, 1e-9)      // (60+70+80+100)/4, not a mean of means
        assertEquals(60L, b[0].min); assertEquals(100L, b[0].max); assertEquals(4, b[0].count)
        assertEquals(t0.plusSeconds(600), b[1].start)
    }
}

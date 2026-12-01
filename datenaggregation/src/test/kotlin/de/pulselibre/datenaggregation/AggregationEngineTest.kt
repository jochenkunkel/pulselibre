package de.pulselibre.datenaggregation

import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

class AggregationEngineTest {
    @Test fun defaultsAndIndependentSwitches() {
        val policy = AggregationPolicy()
        assertTrue(policy.activeAt(Resolution.FIVE_MINUTES, Duration.ofDays(9)))
        assertFalse(policy.activeAt(Resolution.FIVE_MINUTES, Duration.ofDays(10)))
        assertTrue(policy.activeAt(Resolution.DAY, Duration.ofDays(9000)))
        val disabled = policy.copy(tiers = policy.tiers + (Resolution.FIVE_MINUTES to Retention(false, Duration.ofDays(10))))
        assertFalse(disabled.activeAt(Resolution.FIVE_MINUTES, Duration.ZERO))
        assertTrue(disabled.activeAt(Resolution.HOUR, Duration.ZERO))
    }

    @Test fun weightedMeanAndIncompleteBucket() {
        val start = Instant.parse("2026-12-01T10:00:00Z")
        val samples = listOf(Sample(start, 60.0), Sample(start.plusSeconds(5), 120.0),
            Sample(start.plusSeconds(60), 90.0))
        assertTrue(AggregationEngine.aggregate(samples, Resolution.FIVE_MINUTES,
            ZoneId.of("UTC"), start.plusSeconds(299)).isEmpty())
        val buckets = AggregationEngine.aggregate(samples, Resolution.FIVE_MINUTES,
            ZoneId.of("UTC"), start.plusSeconds(300))
        assertEquals(1, buckets.size)
        assertEquals(90.0, buckets.single().mean, 0.00001)
        assertEquals(60.0, buckets.single().minimum, 0.00001)
        assertEquals(120.0, buckets.single().maximum, 0.00001)
    }

    @Test fun daylightSavingDayIsNotAlways24Hours() {
        val zone = ZoneId.of("Europe/Berlin")
        val spring = AggregationEngine.bounds(Instant.parse("2026-03-29T12:00:00Z"), Resolution.DAY, zone)
        val autumn = AggregationEngine.bounds(Instant.parse("2026-10-25T12:00:00Z"), Resolution.DAY, zone)
        assertEquals(23, Duration.between(spring.first, spring.second).toHours())
        assertEquals(25, Duration.between(autumn.first, autumn.second).toHours())
    }
}

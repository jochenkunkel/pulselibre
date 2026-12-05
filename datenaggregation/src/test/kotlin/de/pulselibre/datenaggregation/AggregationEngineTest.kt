package de.pulselibre.datenaggregation

import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

class AggregationEngineTest {
    @Test fun replacementCoverageRejectsMissingAndOverlappingBuckets() {
        val zone = ZoneId.of("UTC")
        val start = Instant.parse("2026-12-01T10:00:00Z")
        val values = listOf(Sample(start, 70.0), Sample(start.plusSeconds(310), 80.0))
        val watermark = start.plusSeconds(3600)
        val parent = AggregationEngine.aggregate(values, Resolution.HOUR, zone, watermark).single()
        val children = AggregationEngine.aggregate(values, Resolution.FIVE_MINUTES, zone, watermark)
        assertTrue(AggregationEngine.coversExactly(parent, children))
        assertFalse(AggregationEngine.coversExactly(parent, children.take(1)))
        assertFalse(AggregationEngine.coversExactly(parent, listOf(children[0], children[1].copy(start = start))))
    }
    @Test fun defaultsAndIndependentSwitches() {
        val policy = AggregationPolicy()
        assertTrue(policy.retainsRaw(Duration.ofDays(2)))
        assertFalse(policy.retainsRaw(Duration.ofDays(3)))
        assertTrue(policy.activeAt(Resolution.FIVE_MINUTES, Duration.ofDays(9)))
        assertFalse(policy.activeAt(Resolution.FIVE_MINUTES, Duration.ofDays(10)))
        assertTrue(policy.activeAt(Resolution.DAY, Duration.ofDays(9000)))
        val disabled = policy.copy(tiers = policy.tiers + (Resolution.FIVE_MINUTES to Retention(false, Duration.ofDays(10))))
        assertFalse(disabled.activeAt(Resolution.FIVE_MINUTES, Duration.ZERO))
        assertTrue(disabled.activeAt(Resolution.HOUR, Duration.ZERO))
    }

    /** #859 age limits are total age since measurement: kept just before the limit, gone at the limit. */
    @Test fun defaultAgeLimitsForEveryTier() {
        val policy = AggregationPolicy()
        val tick = Duration.ofMillis(1)
        assertTrue(policy.retainsRaw(Duration.ofDays(3).minus(tick)))
        assertFalse(policy.retainsRaw(Duration.ofDays(3)))
        for ((tier, days) in listOf(Resolution.FIVE_MINUTES to 10L, Resolution.FIFTEEN_MINUTES to 15L,
                Resolution.HOUR to 30L, Resolution.THREE_HOURS to 365L)) {
            assertTrue("$tier", policy.activeAt(tier, Duration.ofDays(days).minus(tick)))
            assertFalse("$tier", policy.activeAt(tier, Duration.ofDays(days)))
        }
        assertTrue(policy.activeAt(Resolution.DAY, Duration.ofDays(100 * 365L)))
    }
    /** #859: the raw boundary is a local midnight, also when the span contains a DST change (23/25-hour days). */
    @Test fun calendarCutoffIsLocalMidnightAcrossDst() {
        val berlin = ZoneId.of("Europe/Berlin")
        // 01.04.2026 10:00 local; 4 days back (28.03.) crosses the spring change on 29.03.
        assertEquals(Instant.parse("2026-03-27T23:00:00Z"),
            RetentionPolicy.calendarCutoff(Instant.parse("2026-04-01T08:00:00Z"), 4, berlin))
        // 27.10.2026 local; 4 days back (23.10.) crosses the autumn change on 25.10.
        assertEquals(Instant.parse("2026-10-22T22:00:00Z"),
            RetentionPolicy.calendarCutoff(Instant.parse("2026-10-27T09:00:00Z"), 4, berlin))
        // Just after local midnight belongs to the new day; 0 days is today's midnight.
        assertEquals(Instant.parse("2026-12-04T23:00:00Z"),
            RetentionPolicy.calendarCutoff(Instant.parse("2026-12-04T23:00:01Z"), 0, berlin))
        assertEquals(1_000L * 86_400L * 2, RetentionPolicy.calendarCutoffMs(1_000L * 86_400L * 5 + 5, 3, ZoneId.of("UTC")))
        assertThrows(IllegalArgumentException::class.java) { RetentionPolicy.calendarCutoff(Instant.EPOCH, -1, berlin) }
    }
    @Test fun unlimitedRawRetentionIsDifferentFromDisabledAggregateTiers() {
        val policy = AggregationPolicy(rawRetention = null)
        assertTrue(policy.retainsRaw(Duration.ofDays(9000)))
        assertTrue(policy.activeAt(Resolution.DAY, Duration.ofDays(9000)))
        val noFine = policy.copy(tiers = policy.tiers + (Resolution.FIVE_MINUTES to
            Retention(false, Duration.ofDays(10))))
        assertTrue(noFine.retainsRaw(Duration.ofDays(9000)))
        assertFalse(noFine.activeAt(Resolution.FIVE_MINUTES, Duration.ZERO))
    }

    @Test fun retentionReplacementPolicyUsesOnlyEnabledLongerLivedTiers() {
        val defaults = AggregationPolicy.defaults()
        assertEquals(listOf(Resolution.FIFTEEN_MINUTES, Resolution.HOUR, Resolution.THREE_HOURS,
            Resolution.DAY), RetentionPolicy.longerLivedReplacements(Resolution.FIVE_MINUTES, defaults))

        val changed = defaults + (Resolution.FIFTEEN_MINUTES to Retention(false, Duration.ofDays(15))) +
            (Resolution.HOUR to Retention(true, Duration.ofDays(5))) +
            (Resolution.THREE_HOURS to Retention(true, Duration.ofDays(10)))
        assertEquals(listOf(Resolution.DAY),
            RetentionPolicy.longerLivedReplacements(Resolution.FIVE_MINUTES, changed))
        assertTrue(RetentionPolicy.longerLivedReplacements(Resolution.DAY, defaults).isEmpty())
        assertTrue(RetentionPolicy.longerLivedReplacements(Resolution.DAY,
            defaults + (Resolution.DAY to Retention(false, null))).isEmpty())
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

    @Test fun tieBreakerIsStableAndFirstTimestampIsReturned() {
        val start = Instant.parse("2026-12-01T10:00:00Z")
        val values = listOf(
            Sample(start.plusSeconds(60), 7.0, "c"),
            Sample(start, 5.0, "b"),
            Sample(start, 9.0, "a")
        )
        val bucket = AggregationEngine.aggregate(values, Resolution.HOUR, ZoneId.of("UTC"), start.plusSeconds(3600)).single()
        assertEquals(start, bucket.firstTime)
        assertEquals(start.plusSeconds(60), bucket.lastTime)
        val tied = AggregationEngine.aggregate(listOf(
            Sample(start, 5.0, "b"), Sample(start, 9.0, "a")
        ), Resolution.HOUR, ZoneId.of("UTC"), start.plusSeconds(3600)).single()
        assertEquals(5.0, tied.lastValue, 0.0)
    }

    @Test fun daylightSavingDayIsNotAlways24Hours() {
        val zone = ZoneId.of("Europe/Berlin")
        val spring = AggregationEngine.bounds(Instant.parse("2026-03-29T12:00:00Z"), Resolution.DAY, zone)
        val autumn = AggregationEngine.bounds(Instant.parse("2026-10-25T12:00:00Z"), Resolution.DAY, zone)
        assertEquals(23, Duration.between(spring.first, spring.second).toHours())
        assertEquals(25, Duration.between(autumn.first, autumn.second).toHours())
    }
    @Test fun fiveAndFifteenMinuteBoundaries() {
        val zone = ZoneId.of("UTC")
        val t = Instant.parse("2026-12-01T10:14:59Z")
        val five = AggregationEngine.bounds(t, Resolution.FIVE_MINUTES, zone)
        val fifteen = AggregationEngine.bounds(t, Resolution.FIFTEEN_MINUTES, zone)
        assertEquals(Instant.parse("2026-12-01T10:10:00Z"), five.first)
        assertEquals(Instant.parse("2026-12-01T10:15:00Z"), five.second)
        assertEquals(Instant.parse("2026-12-01T10:00:00Z"), fifteen.first)
        assertEquals(Instant.parse("2026-12-01T10:15:00Z"), fifteen.second)
    }

    @Test fun cumulativeCounterKeepsLastSnapshotNotAverage() {
        val start = Instant.parse("2026-12-01T10:00:00Z")
        val values = listOf(Sample(start, 100.0), Sample(start.plusSeconds(60), 110.0),
            Sample(start.plusSeconds(120), 125.0))
        val result = AggregationEngine.counterSnapshots(values, Resolution.FIVE_MINUTES,
            ZoneId.of("UTC"), start.plusSeconds(300))
        assertEquals(1, result.size)
        assertEquals(125.0, result.single().value, 0.00001)
    }

    @Test fun dstRepeatedHourIsNotMerged() {
        val zone = ZoneId.of("Europe/Berlin")
        val first = AggregationEngine.bounds(Instant.parse("2026-10-25T00:15:00Z"),
            Resolution.HOUR, zone)
        val second = AggregationEngine.bounds(Instant.parse("2026-10-25T01:15:00Z"),
            Resolution.HOUR, zone)
        assertNotEquals(first.first, second.first)
        assertEquals(first.second, second.first)
    }

    @Test fun fineBucketsPartitionBothTransitionDays() {
        val zone = ZoneId.of("Europe/Berlin")
        for (day in listOf("2026-03-29", "2026-10-25")) {
            val date = java.time.LocalDate.parse(day)
            val start = date.atStartOfDay(zone).toInstant()
            val end = date.plusDays(1).atStartOfDay(zone).toInstant()
            for (tier in listOf(Resolution.FIVE_MINUTES, Resolution.FIFTEEN_MINUTES, Resolution.HOUR, Resolution.THREE_HOURS)) {
                var cursor = start
                while (cursor < end) {
                    val b = AggregationEngine.bounds(cursor, tier, zone)
                    assertEquals(cursor, b.first)
                    assertTrue(b.second > cursor)
                    assertEquals(b, AggregationEngine.bounds(b.second.minusNanos(1), tier, zone))
                    cursor = b.second
                }
                assertEquals(end, cursor)
            }
        }
    }

    @Test fun threeHourBucketTracksSpringForwardWallClock() {
        val zone = ZoneId.of("Europe/Berlin")
        val b = AggregationEngine.bounds(Instant.parse("2026-03-28T23:30:00Z"),
            Resolution.THREE_HOURS, zone)
        assertEquals(Instant.parse("2026-03-27T23:00:00Z"), b.first)
        assertEquals(Instant.parse("2026-03-29T01:00:00Z"), b.second)
    }

    @Test fun threeHourBucketContainsBothRepeatedAutumnHours() {
        val zone = ZoneId.of("Europe/Berlin")
        val first = Instant.parse("2026-10-25T00:15:00Z") // 02:15 CEST
        val second = Instant.parse("2026-10-25T01:15:00Z") // 02:15 CET
        val a = AggregationEngine.bounds(first, Resolution.THREE_HOURS, zone)
        val b = AggregationEngine.bounds(second, Resolution.THREE_HOURS, zone)
        assertEquals(a, b)
        assertTrue(!first.isBefore(a.first) && first.isBefore(a.second))
        assertTrue(!second.isBefore(b.first) && second.isBefore(b.second))
        assertEquals(4L, Duration.between(a.first, a.second).toHours())
    }

    @Test fun threeHourBucketTracksFallBackWallClock() {
        val zone = ZoneId.of("Europe/Berlin")
        val b = AggregationEngine.bounds(Instant.parse("2026-10-24T22:30:00Z"),
            Resolution.THREE_HOURS, zone)
        assertEquals(Instant.parse("2026-10-24T22:00:00Z"), b.first)
        assertEquals(Instant.parse("2026-10-25T02:00:00Z"), b.second)
    }

}

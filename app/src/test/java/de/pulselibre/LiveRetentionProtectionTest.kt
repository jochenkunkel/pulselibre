package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class LiveRetentionProtectionTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private fun at(day: String, hour: Int = 0) = Instant.parse("${day}T${"%02d".format(hour)}:00:00Z").toEpochMilli()
    private fun localStart(day: String) = LocalDate.parse(day).atStartOfDay(zone).toInstant().toEpochMilli()

    @Test fun statusTransitionsProduceClosedAndOpenActivityIntervals() {
        val intervals = LiveRetentionProtection.intervals(listOf(
            LiveRetentionProtection.Status(1_000, 3),
            LiveRetentionProtection.Status(2_000, 1),
            LiveRetentionProtection.Status(3_000, BandActivityStore.READY),
            LiveRetentionProtection.Status(4_000, 0),
            LiveRetentionProtection.Status(5_000, 9)
        ))

        assertEquals(listOf(1_000L to 3_000L, 5_000L to Long.MAX_VALUE), intervals)
    }

    @Test fun cutoffStopsAtFirstActivityDayAndCanResumeAfterActivityRemoval() {
        val day1 = localStart("2026-11-01")
        val day2 = localStart("2026-11-02")
        val proposed = localStart("2026-11-04")
        val activity = at("2026-11-02", 12) to at("2026-11-02", 13)

        assertEquals(day2, LiveRetentionProtection.safeCutoff(day1, proposed, zone, listOf(activity)))
        assertEquals(proposed, LiveRetentionProtection.safeCutoff(day1, proposed, zone, emptyList()))
    }

    @Test fun lateDiscoveredActivityInsideThinnedPrefixBlocksFurtherCutoffAdvance() {
        val previous = localStart("2026-11-03")
        val proposed = localStart("2026-11-05")
        val activity = at("2026-11-02", 12) to at("2026-11-04", 13)

        assertEquals(previous, LiveRetentionProtection.safeCutoff(previous, proposed, zone, listOf(activity)))
    }

    @Test fun completedActivityEntirelyBeforeThinnedPrefixDoesNotBlockLaterDays() {
        val previous = localStart("2026-11-03")
        val proposed = localStart("2026-11-05")
        val activity = at("2026-11-02", 12) to at("2026-11-02", 13)

        assertEquals(proposed, LiveRetentionProtection.safeCutoff(previous, proposed, zone, listOf(activity)))
    }

    @Test fun unfinishedAndReadyCodesHaveExpectedProtection() {
        assertEquals(
            listOf(10L to 20L),
            LiveRetentionProtection.intervals(listOf(
                LiveRetentionProtection.Status(10L, 5),
                LiveRetentionProtection.Status(20L, BandActivityStore.NONE)
            ))
        )
        assertEquals(emptyList<Pair<Long, Long>>(), LiveRetentionProtection.intervals(listOf(
            LiveRetentionProtection.Status(10L, BandActivityStore.NONE),
            LiveRetentionProtection.Status(20L, BandActivityStore.READY)
        )))
        assertEquals(listOf(10L to 20L), LiveRetentionProtection.intervals(listOf(
            LiveRetentionProtection.Status(10L, Int.MIN_VALUE),
            LiveRetentionProtection.Status(20L, BandActivityStore.READY)
        )))
    }

    @Test fun onlyFreshCurrentlyRunningStatusKeepsAnOpenIntervalProtected() {
        val now = at("2026-12-03", 12)
        val start = now - 60 * 60_000L
        assertEquals(null, LiveRetentionProtection.currentStatusInterval(listOf(
            LiveRetentionProtection.Status(start, 3),
            LiveRetentionProtection.Status(now, BandActivityStore.READY)
        ), now))
        assertEquals(start to Long.MAX_VALUE, LiveRetentionProtection.currentStatusInterval(listOf(
            LiveRetentionProtection.Status(start, 3),
            LiveRetentionProtection.Status(now - 5 * 60_000L, 3)
        ), now))
        assertEquals(null, LiveRetentionProtection.currentStatusInterval(listOf(
            LiveRetentionProtection.Status(now - BandActivityStore.MAX_AGE_MS - 1, 3)
        ), now))
    }
}

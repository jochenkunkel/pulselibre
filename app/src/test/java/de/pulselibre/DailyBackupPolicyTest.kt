package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class DailyBackupPolicyTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val settings = DailyBackupPolicy.Settings(hour = 2, minute = 30)

    @Test fun schedulesTodayWhenConfiguredTimeIsStillAhead() {
        val now = ZonedDateTime.of(2026, 12, 3, 1, 0, 0, 0, zone)
        assertEquals(ZonedDateTime.of(2026, 12, 3, 2, 30, 0, 0, zone),
            DailyBackupPolicy.nextRunAfter(now, settings))
    }

    @Test fun schedulesNextDayWhenConfiguredTimeHasPassedOrIsNow() {
        val after = ZonedDateTime.of(2026, 12, 3, 2, 31, 0, 0, zone)
        val exact = ZonedDateTime.of(2026, 12, 3, 2, 30, 0, 0, zone)
        assertEquals(ZonedDateTime.of(2026, 12, 4, 2, 30, 0, 0, zone),
            DailyBackupPolicy.nextRunAfter(after, settings))
        assertEquals(ZonedDateTime.of(2026, 12, 4, 2, 30, 0, 0, zone),
            DailyBackupPolicy.nextRunAfter(exact, settings))
    }

    @Test fun springGapAdvancesByTheZoneTransition() {
        val now = ZonedDateTime.of(2026, 3, 29, 1, 0, 0, 0, zone)
        assertEquals(ZonedDateTime.of(2026, 3, 29, 3, 30, 0, 0, zone),
            DailyBackupPolicy.nextRunAfter(now, settings))
    }

    @Test fun autumnOverlapSelectsOneStableOccurrence() {
        val now = ZonedDateTime.ofInstant(Instant.parse("2026-10-25T00:00:00Z"), zone)
        val next = DailyBackupPolicy.nextRunAfter(now, settings)
        assertEquals(Instant.parse("2026-10-25T00:30:00Z"), next.toInstant())
    }

    @Test fun returnedDelayIsPositiveAndMatchesTheNextWallTime() {
        val now = ZonedDateTime.of(2026, 12, 3, 23, 0, 0, 0, zone)
        assertEquals(Duration.ofHours(3).plusMinutes(30), DailyBackupPolicy.delayUntilNext(now, settings))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidRotationCount() {
        DailyBackupPolicy.Settings(keepCount = 0)
    }
}

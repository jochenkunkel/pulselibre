package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class GamificationAdapterTest {
    private val zone = ZoneId.of("Europe/Berlin")

    @Test fun latestGoalPerDayUsesLatestReadingAndRejectsConflictsOrInvalidValues() {
        val day = "2026-12-25"
        val rows = listOf(
            Instant.parse("2026-12-25T06:00:00Z") to 8_000.0,
            Instant.parse("2026-12-25T10:00:00Z") to 10_000.0,
            Instant.parse("2026-12-24T06:00:00Z") to 9_000.0,
            Instant.parse("2026-12-24T10:00:00Z") to 12_000.0,
            Instant.parse("2026-12-24T10:00:00Z") to 12_500.0, // conflict at latest instant
            Instant.parse("2026-12-23T10:00:00Z") to 0.0, // invalid sentinel, ignored
            Instant.parse("2026-12-23T11:00:00Z") to Double.NaN,
        )
        val result = DatabaseGamificationReadPort.latestGoalPerDay(rows, zone)
        assertEquals(mapOf(java.time.LocalDate.parse(day) to 10_000), result)
        assertTrue(java.time.LocalDate.parse("2026-12-24") !in result)
        assertTrue(java.time.LocalDate.parse("2026-12-23") !in result)
    }

    @Test fun latestGoalPerDayKeepsSameInstantDuplicateValue() {
        val rows = listOf(
            Instant.parse("2026-12-25T10:00:00Z") to 10_000.0,
            Instant.parse("2026-12-25T10:00:00Z") to 10_000.0,
        )
        assertEquals(mapOf(java.time.LocalDate.parse("2026-12-25") to 10_000), DatabaseGamificationReadPort.latestGoalPerDay(rows, zone))
    }

    @Test fun sharePaletteMatchesActivityShareImage() {
        val share = GamificationShareImage
        assertEquals(1080, share.W)
        assertEquals(1350, share.H)
    }
}

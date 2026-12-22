package de.pulselibre

import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TileActiveCaloriesReadPortTest {
    private val request = TileActiveCaloriesReadRequest(
        dayStartMs = 1_000L,
        endMs = 2_000L,
        day = LocalDate.of(2026, 12, 21),
        zone = ZoneOffset.UTC
    )

    @Test fun helperReturnsPortSnapshotAndPassesRequest() {
        val expected = TileActiveCaloriesSnapshot(
            dayTotal = MonitoringDailyTotals.DayTotal(LocalDate.of(2026, 12, 21), 180.0, 1, true),
            latestMs = 1_800L
        )
        val actual = readTileActiveCaloriesOrEmpty(TileActiveCaloriesReadPort { requested ->
            assertEquals(request, requested)
            expected
        }, request)
        assertEquals(expected, actual)
    }

    @Test fun helperReturnsEmptySnapshotWhenPortFails() {
        val actual = readTileActiveCaloriesOrEmpty(TileActiveCaloriesReadPort { error("busy") }, request)
        assertNull(actual.dayTotal)
        assertNull(actual.latestMs)
    }
}

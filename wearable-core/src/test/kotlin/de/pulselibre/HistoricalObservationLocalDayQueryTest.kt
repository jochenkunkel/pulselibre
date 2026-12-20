package de.pulselibre

import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoricalObservationLocalDayQueryTest {
    @Test fun rangeAndCountFactoriesUseTheSameHalfOpenLocalDay() {
        val day = LocalDate.of(2026, 12, 20)
        val zone = ZoneId.of("Europe/Berlin")

        val range = HistoricalObservationQuery.forLocalDay(day, zone, metric = "heart_rate")
        val count = HistoricalObservationCountQuery.forLocalDay(day, zone, metric = "heart_rate")

        assertEquals(day.atStartOfDay(zone).toInstant(), range.startInclusive)
        assertEquals(day.plusDays(1).atStartOfDay(zone).toInstant(), range.endExclusive)
        assertEquals(range.startInclusive, count.startInclusive)
        assertEquals(range.endExclusive, count.endExclusive)
        assertEquals(Duration.ofHours(24), Duration.between(range.startInclusive, range.endExclusive))
    }

    @Test fun localDayWindowAccountsForShortAndLongDstDays() {
        val zone = ZoneId.of("Europe/Berlin")
        val springForward = HistoricalObservationLocalDayWindow(LocalDate.of(2026, 3, 29), zone)
        val fallBack = HistoricalObservationLocalDayWindow(LocalDate.of(2026, 10, 25), zone)

        assertEquals(Duration.ofHours(23), Duration.between(springForward.startInclusive, springForward.endExclusive))
        assertEquals(Duration.ofHours(25), Duration.between(fallBack.startInclusive, fallBack.endExclusive))
    }

    @Test fun queryFactoryPreservesFiltersAndPagingOptions() {
        val after = HistoricalObservationQuery.Cursor(10L, "device", "heart_rate", "sample")
        val query = HistoricalObservationQuery.forLocalDay(
            day = LocalDate.of(2026, 12, 20),
            zone = ZoneId.of("UTC"),
            metric = "heart_rate",
            deviceId = "device",
            limit = 50,
            after = after
        )

        assertEquals("heart_rate", query.metric)
        assertEquals("device", query.deviceId)
        assertEquals(50, query.limit)
        assertEquals(after, query.after)
    }
}

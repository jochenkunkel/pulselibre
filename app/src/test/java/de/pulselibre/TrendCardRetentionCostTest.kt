package de.pulselibre

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM micro-measurement for the cost of one extra TrendCard refresh if a successful retention/rollup/aggregation
 * commit invalidated TrendCache. It measures only the pure aggregation/analysis after an already batched read; it does
 * not measure SQLite I/O or UI rendering and makes no hardware/energy claim.
 */
class TrendCardRetentionCostTest {
    private fun result(today: LocalDate): TrendCardReadResult {
        val zone = ZoneId.of("UTC")
        val rest = (1..180).map { day ->
            val at = today.minusDays(day.toLong()).atStartOfDay(zone).toInstant().plusSeconds(12 * 3600L)
            at to (58.0 + (day % 5))
        }
        val steps = (1..180).map { day ->
            val at = today.minusDays(day.toLong()).atStartOfDay(zone).toInstant().plusSeconds(12 * 3600L)
            at to (5000.0 + (day % 7) * 250.0)
        }
        val stepsToday = steps + (today.atStartOfDay(zone).toInstant().plusSeconds(12 * 3600L) to 6000.0)
        return TrendCardReadResult(rest, steps, stepsToday, emptyList(), emptyList(), emptyList(), emptyList())
    }

    @Test fun oneTargetedInvalidationRefreshCostIsSmallButMeasurable() {
        val today = LocalDate.of(2026, 12, 23)
        val zone = ZoneId.of("UTC")
        val data = result(today)
        val loader = TrendCardDataLoader(TrendCardReadPort { data })
        repeat(20) { loader.load(today, zone) }
        val samples = ArrayList<Long>()
        repeat(200) {
            val started = System.nanoTime()
            val loaded = loader.load(today, zone)
            samples += System.nanoTime() - started
            assertTrue(loaded.steps.isNotEmpty() && loaded.rest.isNotEmpty())
        }
        val sorted = samples.sorted()
        val median = sorted[sorted.size / 2]
        println(
            "TREND_CACHE_REFRESH_COST runs=${samples.size} rowsPerSeries=180 " +
                "medianUs=${"%.1f".format(java.util.Locale.ROOT, median / 1000.0)} " +
                "p95Us=${"%.1f".format(java.util.Locale.ROOT, sorted[(sorted.size * 95) / 100] / 1000.0)} " +
                "maxUs=${"%.1f".format(java.util.Locale.ROOT, sorted.last() / 1000.0)} scope=pure_analysis_after_batched_read"
        )
        assertTrue("refresh cost measurement must be positive", median > 0L)
    }

    @Test fun multipleInvalidationsEachRequireOneRefreshAndInFlightRefreshCanRepopulateStaleCache() {
        val today = LocalDate.of(2026, 12, 23)
        val zone = ZoneId.of("UTC")
        val data = result(today)
        var reads = 0
        val loader = TrendCardDataLoader(TrendCardReadPort { reads++; data })
        repeat(5) {
            TrendCache.invalidate()
            val refreshed = loader.load(today, zone)
            TrendCache.store(refreshed)
            assertTrue(TrendCache.fresh(System.currentTimeMillis(), today) === refreshed)
        }
        assertEquals("each targeted invalidation needs its own refresh; no coalescing in this helper", 5, reads)

        // Deterministic in-process sequence: a refresh that started before invalidation returns afterwards and
        // stores its stale result through the current API. This documents the race risk without changing semantics.
        TrendCache.invalidate()
        val stale = loader.load(today, zone)
        TrendCache.invalidate()
        TrendCache.store(stale)
        assertTrue("current API re-populates cache from an in-flight stale refresh", TrendCache.fresh(System.currentTimeMillis(), today) === stale)
        TrendCache.invalidate()
    }
}

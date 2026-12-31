package de.pulselibre

import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * JVM-only orientation microbenchmark for the pure dashboard aggregation layer (#1418). The compared numbers measure
 * different pure functions on synthetic inputs; they are NOT a before/after comparison of the productive dashboard
 * path. Android UI, frame timing, SQLite reads, energy and hardware remain out of scope (see B14 evidence note in
 * docs/architecture/DASHBOARD_TILES.md).
 */
class DashboardTilePerformanceTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val today = LocalDate.of(2026, 12, 28)
    private val day = DashboardDay(today, zone)
    private val now = today.atTime(12, 0).atZone(zone).toInstant()

    private fun median(samples: List<Double>): Double = samples.sorted()[samples.size / 2]

    @Test fun existingTileInsightBaselineAndNewStatisticsStayBoundedOnComparableSyntheticData() {
        val todayPoints = (0 until 720).map { minute ->
            DayObservation(
                day.start.plusSeconds(minute * 60L),
                (60 + (minute % 40)).toLong(),
            )
        }
        val descriptor = DashboardTileCatalog.descriptor(DashboardTileCatalog.idFor(DashboardMeasurement.PULSE))!!
        val daily = (1..60).associate { offset ->
            today.minusDays(offset.toLong()) to (60.0 + (offset % 17))
        }
        val rawPoints = (0 until 60).flatMap { offset ->
            val d = today.minusDays((offset + 1).toLong())
            (0 until 720).map { minute ->
                d.atStartOfDay(zone).toInstant().plusSeconds(minute * 60L) to (60.0 + ((offset + minute) % 40))
            }
        }

        // Warmup and baseline: unchanged existing per-tile summarizer (pre-change path).
        repeat(5) { TileInsightCalc.summarize(DashboardMeasurement.PULSE, todayPoints, day, now, listOf(60.0, 61.0, 62.0)) }
        val baseline = (0 until 7).map {
            val b = System.nanoTime()
            TileInsightCalc.summarize(DashboardMeasurement.PULSE, todayPoints, day, now, listOf(60.0, 61.0, 62.0))
            (System.nanoTime() - b) / 1_000_000.0
        }
        val insights = todayPoints.let { points ->
            List(7) { TileInsightCalc.summarize(DashboardMeasurement.PULSE, points, day, now, listOf(60.0, 61.0, 62.0)) }
        }
        val statsSamples = insights.map { insight ->
            val b = System.nanoTime()
            DashboardStatisticsCalculator.summarize(descriptor, insight, daily, today, lastUpdated = now, sourcesNote = "synthetic")
            (System.nanoTime() - b) / 1_000_000.0
        }
        // Daily range transformation over 60 days x 720 synthetic readings (43,200 raw points).
        repeat(1) { DashboardDailyValues.summarize(rawPoints, DashboardMeasurement.PULSE, zone, today.minusDays(60), today) }
        val dailySamples = (0 until 5).map {
            val b = System.nanoTime()
            val out = DashboardDailyValues.summarize(rawPoints, DashboardMeasurement.PULSE, zone, today.minusDays(60), today)
            assertTrue(out.size == 60)
            (System.nanoTime() - b) / 1_000_000.0
        }
        val configSamples = (0 until 7).map {
            val b = System.nanoTime()
            val encoded = DashboardTileCatalog.encodeConfigs(DashboardTileCatalog.descriptors().associate { d ->
                d.id to d.supportedFeatures
            })
            val decoded = DashboardTileCatalog.decodeConfigs(encoded)
            assertTrue(decoded.size >= DashboardTileCatalog.descriptors().count { it.supportedFeatures.isNotEmpty() })
            (System.nanoTime() - b) / 1_000_000.0
        }
        println(
            "G812A dashboard baselineSummarizeMs=${"%.3f".format(Locale.ROOT, median(baseline))} " +
                "newStatisticsMs=${"%.3f".format(Locale.ROOT, median(statsSamples))} " +
                "daily43200PointsMs=${"%.3f".format(Locale.ROOT, median(dailySamples))} " +
                "configRoundTripMs=${"%.3f".format(Locale.ROOT, median(configSamples))}",
        )
        assertTrue(median(baseline) < 500.0)
        assertTrue(median(statsSamples) < 50.0)
        assertTrue(median(dailySamples) < 2_000.0)
    }
}

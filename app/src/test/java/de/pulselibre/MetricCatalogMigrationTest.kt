package de.pulselibre

import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Golden tests for the existing display/science/dashboard bounds before and after MetricCatalog migration. */
class MetricCatalogMigrationTest {
    @Test
    fun historySpecsKeepExactUnitsAliasesAndDisplayBounds() {
        data class Expected(
            val key: String, val unit: String, val metrics: Set<String>,
            val min: Double, val max: Double, val hardMax: Int, val alwaysShown: Boolean
        )
        val expected = listOf(
            Expected("heart_rate", "bpm", setOf("heart_rate", "bpm"), 1.0, 240.0, 240, true),
            Expected("spo2", "%", setOf("spo2", "spo2_percent"), 50.0, 100.0, 100, true),
            Expected("stress", "", setOf("stress"), 0.0, 100.0, 100, false),
            Expected("respiration", "/min", setOf("respiration", "breaths_per_min"), 1.0, 60.0, 60, false),
            Expected("resting_heart_rate", "bpm", setOf("current_day_resting_heart_rate", "resting_bpm"), 1.0, 240.0, 240, false),
            Expected("hrv", "ms", setOf("hrv"), 1.0, 300.0, 300, false),
            Expected("body_battery", "", setOf("body_battery"), 0.0, 100.0, 100, false)
        )
        assertEquals(expected.size, HistoryMetricCatalog.SPECS.size)
        for ((index, exp) in expected.withIndex()) {
            val spec = HistoryMetricCatalog.SPECS[index]
            assertEquals(exp.key, spec.key)
            assertEquals(exp.unit, spec.unit)
            assertEquals(exp.metrics, spec.metrics)
            assertEquals(exp.min, spec.minValid, 0.0)
            assertEquals(exp.max, spec.maxValid, 0.0)
            assertEquals(exp.hardMax, spec.hardMaximum)
            assertEquals(exp.alwaysShown, spec.alwaysShown)
        }
        // Deliberate context differences remain intact after deriving from the central catalog.
        val respiration = HistoryMetricCatalog.SPECS.first { it.key == "respiration" }
        assertFalse(HistoryMetricCatalog.group(listOf(Triple("respiration", 1L, 61.0))).containsKey("respiration"))
        assertTrue(HistoryMetricCatalog.group(listOf(Triple("respiration", 1L, 60.0))).containsKey("respiration"))
        assertEquals(60.0, respiration.maxValid, 0.0)
    }

    @Test
    fun scienceSpecsKeepExactSourceRulesBoundsAndStatusCodes() {
        data class Expected(
            val spec: ScienceSeriesSpec, val metric: String, val unit: String,
            val min: Double?, val minInclusive: Boolean, val max: Double?, val quality: SeriesQuality,
            val statuses: Set<Double> = emptySet()
        )
        val expected = listOf(
            Expected(ScienceSeriesLoader.HEART_RATE_BAND, "heart_rate", "bpm", 1.0, true, 240.0, SeriesQuality.VALID),
            Expected(ScienceSeriesLoader.HEART_RATE_BAND_ACTIVITY, "heart_rate", "bpm", 1.0, true, 240.0, SeriesQuality.VALID),
            Expected(ScienceSeriesLoader.DISTANCE_BAND, "distance", "m", 0.0, true, null, SeriesQuality.VALID),
            Expected(ScienceSeriesLoader.SPEED_BAND, "speed", "m/s", 0.0, true, null, SeriesQuality.VALID),
            Expected(ScienceSeriesLoader.SPO2_BAND, "spo2", "percent", 1.0, true, 100.0, SeriesQuality.UNVERIFIED),
            Expected(ScienceSeriesLoader.RESPIRATION_BAND, "respiration", "breaths/min", 0.0, false, 100.0, SeriesQuality.VALID),
            Expected(ScienceSeriesLoader.STRESS_BAND, "stress", "device_scale", 1.0, true, 100.0, SeriesQuality.VALID),
            Expected(ScienceSeriesLoader.HRV_BAND, "hrv", "ms", 0.0, false, 300.0, SeriesQuality.UNVERIFIED),
            Expected(ScienceSeriesLoader.RESTING_HR_BAND, "current_day_resting_heart_rate", "bpm", 1.0, true, 240.0, SeriesQuality.VALID),
            Expected(ScienceSeriesLoader.HEART_RATE_LIVE, "bpm", "bpm", 1.0, true, 240.0, SeriesQuality.VALID),
            Expected(ScienceSeriesLoader.SPO2_LIVE, "spo2_percent", "%", 1.0, true, 100.0, SeriesQuality.UNVERIFIED),
            Expected(ScienceSeriesLoader.RESPIRATION_LIVE, "breaths_per_min", "breaths/min", 1.0, true, 100.0, SeriesQuality.VALID,
                setOf(-100.0, -200.0, -300.0)),
            Expected(ScienceSeriesLoader.STRESS_LIVE, "stress", "device_scale", 0.0, true, 100.0, SeriesQuality.VALID)
        )
        for (exp in expected) {
            val spec = exp.spec
            assertEquals(exp.metric, spec.metric)
            assertEquals(exp.unit, spec.unit)
            assertEquals(exp.min, spec.validValues.minimum)
            assertEquals(exp.minInclusive, spec.validValues.minimumInclusive)
            assertEquals(exp.max, spec.validValues.maximum)
            assertEquals(exp.quality, spec.validQuality)
            assertEquals(exp.statuses, spec.statusValues)
        }
        // Explicit context differences versus HistoryMetricCatalog remain intentional.
        assertEquals("percent", ScienceSeriesLoader.SPO2_BAND.unit)
        assertEquals("%", ScienceSeriesLoader.SPO2_LIVE.unit)
        assertEquals(1.0, ScienceSeriesLoader.STRESS_BAND.validValues.minimum)
        assertEquals(0.0, ScienceSeriesLoader.STRESS_LIVE.validValues.minimum)
        assertEquals(0.0, ScienceSeriesLoader.RESPIRATION_BAND.validValues.minimum)
        assertFalse(ScienceSeriesLoader.RESPIRATION_BAND.validValues.minimumInclusive)
        assertEquals(1.0, ScienceSeriesLoader.RESPIRATION_LIVE.validValues.minimum)
        assertEquals("current_day_resting_heart_rate", ScienceSeriesLoader.RESTING_HR_BAND.metric)
        assertEquals(setOf("current_day_resting_heart_rate", "resting_bpm"),
            MetricCatalog.RESTING_HEART_RATE_DAY.sourceKeys(MetricSource.FIT) +
                MetricCatalog.RESTING_HEART_RATE_DAY.sourceKeys(MetricSource.LIVE))
    }

    @Test
    fun dashboardUnitsAndBoundsStayExactAndDistinctPerContext() {
        val expected = mapOf(
            DashboardMeasurement.PULSE to ("bpm" to (1..240)),
            DashboardMeasurement.RESTING_PULSE to ("bpm" to (1..240)),
            DashboardMeasurement.STEPS to ("" to (0..Int.MAX_VALUE)),
            DashboardMeasurement.GOAL to ("" to (1..Int.MAX_VALUE)),
            DashboardMeasurement.OXYGEN to ("%" to (1..100)),
            DashboardMeasurement.RR to ("ms" to (1..Int.MAX_VALUE)),
            DashboardMeasurement.STRESS to ("Geräteskala 0–100" to (0..100)),
            DashboardMeasurement.BODY_BATTERY to ("Geräteskala 0–100" to (0..100)),
            DashboardMeasurement.RESPIRATION to ("Atemzüge/min" to (1..100)),
            DashboardMeasurement.CALORIES_TOTAL to ("" to (0..Int.MAX_VALUE)),
            DashboardMeasurement.CALORIES_ACTIVE to ("" to (0..Int.MAX_VALUE)),
            DashboardMeasurement.MODERATE to ("min" to (0..Int.MAX_VALUE)),
            DashboardMeasurement.VIGOROUS to ("min" to (0..Int.MAX_VALUE))
        )
        for ((measurement, expectation) in expected) {
            val (unit, acceptedRange) = expectation
            assertEquals(measurement.name, unit, measurement.unit)
            assertEquals(measurement.name, 0 in acceptedRange, measurement.accepts(0L))
            assertEquals(measurement.name, false, measurement.accepts(-1L))
            assertEquals(measurement.name, false, measurement.accepts(Long.MIN_VALUE))
        }
        assertTrue(MetricCatalog.contextRule(MetricCatalog.STEPS.key, MetricCatalog.Use.DASHBOARD_DISPLAY)!!.range!!.contains(0.0))
        assertFalse(MetricCatalog.contextRule(MetricCatalog.GOAL.key, MetricCatalog.Use.DASHBOARD_DISPLAY)!!.range!!.contains(0.0))
    }
}

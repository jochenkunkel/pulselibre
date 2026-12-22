package de.pulselibre.datenaggregation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetricCatalogTest {
    @Test
    fun aggregationAllowlistsMatchTheHistoricalGoldenMaps() {
        assertEquals(
            mapOf(
                "heart_rate" to MetricKind.GAUGE,
                "spo2" to MetricKind.GAUGE,
                "respiration" to MetricKind.GAUGE,
                "stress" to MetricKind.GAUGE,
                "hrv" to MetricKind.GAUGE,
                "resting_heart_rate" to MetricKind.GAUGE,
                "current_day_resting_heart_rate" to MetricKind.GAUGE,
                "speed" to MetricKind.GAUGE,
                "skin_temperature_deviation" to MetricKind.GAUGE,
                "skin_temperature_7_day_deviation" to MetricKind.GAUGE,
                "distance" to MetricKind.COUNTER,
                "active_time" to MetricKind.COUNTER,
                "active_calories" to MetricKind.COUNTER,
                "monitoring_cycles" to MetricKind.COUNTER,
                "moderate_activity_minutes" to MetricKind.COUNTER,
                "vigorous_activity_minutes" to MetricKind.COUNTER
            ),
            AggregationMetricPolicy.fit
        )
        assertEquals(
            mapOf(
                "bpm" to MetricKind.GAUGE,
                "resting_bpm" to MetricKind.GAUGE,
                "spo2_percent" to MetricKind.GAUGE,
                "stress" to MetricKind.GAUGE,
                "breaths_per_min" to MetricKind.GAUGE,
                "body_battery" to MetricKind.GAUGE,
                "rr_ms" to MetricKind.GAUGE,
                "goal" to MetricKind.COUNTER,
                "steps" to MetricKind.COUNTER,
                "total" to MetricKind.COUNTER,
                "active" to MetricKind.COUNTER,
                "moderate" to MetricKind.COUNTER,
                "vigorous" to MetricKind.COUNTER
            ),
            AggregationMetricPolicy.live
        )
    }

    @Test
    fun allDefinitionsHaveUniqueKeysAndSourceKeys() {
        assertEquals(MetricCatalog.definitions.size, MetricCatalog.byKey.size)
        val seen = mutableSetOf<String>()
        for (definition in MetricCatalog.definitions) {
            for ((source, keys) in definition.sources) {
                for (key in keys) {
                    assertTrue("duplicate $source key $key", seen.add("$source:$key"))
                }
            }
        }
    }

    @Test
    fun contextRulesKeepDeliberatelyDifferentDisplayAndScienceBounds() {
        val spo2History = requireNotNull(MetricCatalog.contextRule(MetricCatalog.SPO2.key, MetricCatalog.Use.HISTORY_DISPLAY))
        val spo2ScienceFit = requireNotNull(
            MetricCatalog.contextRule(MetricCatalog.SPO2.key, MetricCatalog.Use.SCIENCE_ANALYSIS, MetricSource.FIT)
        )
        val spo2ScienceLive = requireNotNull(
            MetricCatalog.contextRule(MetricCatalog.SPO2.key, MetricCatalog.Use.SCIENCE_ANALYSIS, MetricSource.LIVE)
        )
        assertEquals("%", spo2History.unit)
        val spo2HistoryRange = requireNotNull(spo2History.range)
        assertFalse(spo2HistoryRange.contains(49.0))
        assertTrue(spo2HistoryRange.contains(50.0))
        assertEquals("percent", spo2ScienceFit.unit)
        assertEquals("%", spo2ScienceLive.unit)
        val spo2ScienceFitRange = requireNotNull(spo2ScienceFit.range)
        assertTrue(spo2ScienceFitRange.contains(1.0))
        assertTrue(spo2ScienceFitRange.contains(49.0))
        assertEquals(MetricQuality.UNVERIFIED, spo2ScienceFit.quality)

        val respirationHistory = requireNotNull(
            MetricCatalog.contextRule(MetricCatalog.RESPIRATION.key, MetricCatalog.Use.HISTORY_DISPLAY)
        )
        val respirationScienceFit = requireNotNull(
            MetricCatalog.contextRule(MetricCatalog.RESPIRATION.key, MetricCatalog.Use.SCIENCE_ANALYSIS, MetricSource.FIT)
        )
        val respirationScienceLive = requireNotNull(
            MetricCatalog.contextRule(MetricCatalog.RESPIRATION.key, MetricCatalog.Use.SCIENCE_ANALYSIS, MetricSource.LIVE)
        )
        assertEquals("/min", respirationHistory.unit)
        val respirationHistoryRange = requireNotNull(respirationHistory.range)
        assertTrue(respirationHistoryRange.contains(60.0))
        assertFalse(respirationHistoryRange.contains(61.0))
        val respirationScienceFitRange = requireNotNull(respirationScienceFit.range)
        assertTrue(respirationScienceFitRange.contains(0.1))
        assertFalse(respirationScienceFitRange.contains(0.0))
        assertTrue(requireNotNull(respirationScienceLive.range).contains(100.0))
        assertEquals(setOf(-100.0, -200.0, -300.0), respirationScienceLive.statusCodes)

        val stressHistory = requireNotNull(MetricCatalog.contextRule(MetricCatalog.STRESS.key, MetricCatalog.Use.HISTORY_DISPLAY))
        val stressScienceFit = requireNotNull(
            MetricCatalog.contextRule(MetricCatalog.STRESS.key, MetricCatalog.Use.SCIENCE_ANALYSIS, MetricSource.FIT)
        )
        val stressScienceLive = requireNotNull(
            MetricCatalog.contextRule(MetricCatalog.STRESS.key, MetricCatalog.Use.SCIENCE_ANALYSIS, MetricSource.LIVE)
        )
        assertEquals("", stressHistory.unit)
        assertTrue(requireNotNull(stressHistory.range).contains(0.0))
        val stressScienceFitRange = requireNotNull(stressScienceFit.range)
        assertFalse(stressScienceFitRange.contains(0.0))
        assertTrue(stressScienceFitRange.contains(1.0))
        assertTrue(requireNotNull(stressScienceLive.range).contains(0.0))
        assertEquals("Geräteskala 0–100", requireNotNull(
            MetricCatalog.contextRule(MetricCatalog.STRESS.key, MetricCatalog.Use.DASHBOARD_DISPLAY)
        ).unit)

        val goalDashboard = requireNotNull(MetricCatalog.contextRule(MetricCatalog.GOAL.key, MetricCatalog.Use.DASHBOARD_DISPLAY))
        val goalRange = requireNotNull(goalDashboard.range)
        assertFalse(goalRange.contains(0.0))
        assertTrue(goalRange.contains(1.0))
        val stepsDashboard = requireNotNull(MetricCatalog.contextRule(MetricCatalog.STEPS.key, MetricCatalog.Use.DASHBOARD_DISPLAY))
        assertEquals("", stepsDashboard.unit)
        assertTrue(requireNotNull(stepsDashboard.range).contains(0.0))
        assertNull(MetricCatalog.contextRule("unknown_metric", MetricCatalog.Use.HISTORY_DISPLAY))
    }

    @Test
    fun semanticEdgeCasesRemainExplicit() {
        assertEquals("percent", MetricCatalog.SPO2.unit)
        assertEquals(setOf("spo2_percent"), MetricCatalog.SPO2.sourceKeys(MetricSource.LIVE))
        assertEquals(MetricQuality.UNVERIFIED, MetricCatalog.SPO2.quality)
        assertNull(MetricCatalog.SLEEP_LEVEL.kind)
        fun raw(metric: String): MetricRange {
            val rule = requireNotNull(MetricCatalog.contextRule(metric, MetricCatalog.Use.RAW_VALIDATION))
            return requireNotNull(rule.range)
        }
        val sleepRange = raw(MetricCatalog.SLEEP_LEVEL.key)
        assertFalse(sleepRange.contains(-1.0))
        assertFalse(sleepRange.contains(5.0))
        assertTrue(sleepRange.contains(4.0))
        val hrvRange = raw(MetricCatalog.HRV.key)
        assertFalse(hrvRange.contains(0.0))
        assertTrue(hrvRange.contains(300.0))
        val respirationRange = raw(MetricCatalog.RESPIRATION.key)
        assertFalse(respirationRange.contains(0.0))
        assertTrue(respirationRange.contains(0.1))
        val stressRange = raw(MetricCatalog.STRESS.key)
        assertFalse(stressRange.contains(-1.0))
        assertEquals(listOf("current_day_resting_heart_rate"), MetricCatalog.RESTING_HEART_RATE_DAY.sourceKeys(MetricSource.FIT).toList())
        assertEquals(setOf("resting_bpm"), MetricCatalog.RESTING_HEART_RATE_DAY.sourceKeys(MetricSource.LIVE))
        assertNull(AggregationMetricPolicy.fitKind("sleep_level"))
        assertEquals(MetricKind.COUNTER, AggregationMetricPolicy.liveKind("goal"))
    }
}

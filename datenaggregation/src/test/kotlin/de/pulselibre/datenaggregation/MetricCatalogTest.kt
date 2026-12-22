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
    fun semanticEdgeCasesRemainExplicit() {
        assertEquals("percent", MetricCatalog.SPO2.unit)
        assertEquals(setOf("spo2_percent"), MetricCatalog.SPO2.sourceKeys(MetricSource.LIVE))
        assertEquals(MetricQuality.UNVERIFIED, MetricCatalog.SPO2.quality)
        assertNull(MetricCatalog.SLEEP_LEVEL.kind)
        val sleepRange = requireNotNull(MetricCatalog.SLEEP_LEVEL.validRange)
        assertFalse(sleepRange.contains(-1.0))
        assertFalse(sleepRange.contains(5.0))
        assertTrue(sleepRange.contains(4.0))
        val hrvRange = requireNotNull(MetricCatalog.HRV.validRange)
        assertFalse(hrvRange.contains(0.0))
        assertTrue(hrvRange.contains(300.0))
        val respirationRange = requireNotNull(MetricCatalog.RESPIRATION.validRange)
        assertFalse(respirationRange.contains(0.0))
        assertTrue(respirationRange.contains(0.1))
        val stressRange = requireNotNull(MetricCatalog.STRESS.validRange)
        assertFalse(stressRange.contains(-1.0))
        assertEquals(listOf("current_day_resting_heart_rate"), MetricCatalog.RESTING_HEART_RATE_DAY.sourceKeys(MetricSource.FIT).toList())
        assertEquals(setOf("resting_bpm"), MetricCatalog.RESTING_HEART_RATE_DAY.sourceKeys(MetricSource.LIVE))
        assertNull(AggregationMetricPolicy.fitKind("sleep_level"))
        assertEquals(MetricKind.COUNTER, AggregationMetricPolicy.liveKind("goal"))
    }
}

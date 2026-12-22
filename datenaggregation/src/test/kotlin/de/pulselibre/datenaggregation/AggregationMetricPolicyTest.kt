package de.pulselibre.datenaggregation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AggregationMetricPolicyTest {
    @Test
    fun fitGaugesAndCumulativeCountersHaveDifferentAggregationSemantics() {
        assertEquals(MetricKind.GAUGE, AggregationMetricPolicy.fitKind("heart_rate"))
        assertEquals(MetricKind.COUNTER, AggregationMetricPolicy.fitKind("distance"))
        assertEquals(MetricKind.COUNTER, AggregationMetricPolicy.fitKind("active_calories"))
    }

    @Test
    fun liveMetricPolicyIsIndependentFromFitMetricNames() {
        assertEquals(MetricKind.GAUGE, AggregationMetricPolicy.liveKind("bpm"))
        assertEquals(MetricKind.COUNTER, AggregationMetricPolicy.liveKind("steps"))
        assertNull(AggregationMetricPolicy.fitKind("bpm"))
        assertNull(AggregationMetricPolicy.liveKind("heart_rate"))
    }

    @Test
    fun catalogIsTheSingleSourceForTheExportedAllowlists() {
        assertEquals(MetricCatalog.aggregationMap(MetricSource.FIT), AggregationMetricPolicy.fit)
        assertEquals(MetricCatalog.aggregationMap(MetricSource.LIVE), AggregationMetricPolicy.live)
    }

    @Test
    fun unknownEventAndCodeMetricsStayOutsideAggregationAllowlist() {
        assertNull(AggregationMetricPolicy.fitKind("sleep_stage"))
        assertNull(AggregationMetricPolicy.liveKind("activity_type"))
        assertNull(AggregationMetricPolicy.fitKind("not_a_metric"))
    }
}

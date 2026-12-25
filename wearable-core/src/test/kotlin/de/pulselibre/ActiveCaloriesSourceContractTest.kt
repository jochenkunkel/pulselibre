package de.pulselibre

import de.pulselibre.datenaggregation.MetricCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveCaloriesSourceContractTest {
    @Test fun liveAndFitActiveCaloriesRemainDistinctSourcesAndMetricKeys() {
        val live = ActiveCaloriesSource.LIVE_DEVICE_COUNTER
        val fit = ActiveCaloriesSource.FIT_HISTORY
        assertEquals(ActiveCaloriesSourceContract.LIVE_METRIC_KEY, live.metricKey)
        assertEquals(ActiveCaloriesSourceContract.FIT_METRIC_KEY, fit.metricKey)
        assertFalse(live.metricKey == fit.metricKey)
        assertTrue(ActiveCaloriesSourceContract.metricKeysAreDistinct())
        assertTrue(ActiveCaloriesSourceContract.areDistinctSources(live, fit))
        assertFalse(ActiveCaloriesSourceContract.silentMergeOrSumAllowed())
        assertEquals(live, ActiveCaloriesSourceContract.sourceForMetricKey("calories_active_live"))
        assertEquals(fit, ActiveCaloriesSourceContract.sourceForMetricKey("active_calories"))
        assertNull(ActiveCaloriesSourceContract.sourceForMetricKey("calories_active"))
        assertTrue(MetricCatalog.byKey.containsKey(live.metricKey))
        assertTrue(MetricCatalog.byKey.containsKey(fit.metricKey))
        assertTrue(MetricCatalog.CALORIES_ACTIVE_LIVE.key != MetricCatalog.ACTIVE_CALORIES.key)
    }
}

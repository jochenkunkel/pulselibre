package de.pulselibre.fit

import de.pulselibre.FitHistoricalObservations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FitProfileFieldRegistryTest {
    @Test
    fun mapsSupportedRecordFieldsWithTheirOriginalScaling() {
        val distance = FitProfileFieldRegistry.mapping(global = 20, field = 5)

        assertEquals(FitHistoricalObservations.Metric.DISTANCE, distance?.metric)
        assertEquals(6, distance?.baseType)
        assertEquals(123.45, distance?.scale(12_345L) ?: Double.NaN, 0.0001)
        assertNull(FitProfileFieldRegistry.mapping(global = 20, field = 99))
        assertNull(FitProfileFieldRegistry.mapping(global = 999, field = 5))
    }

    @Test
    fun profileScalarNamesAndStoredMetricKeysStayConsistent() {
        assertEquals(
            FitHistoricalObservations.Metric.HRV,
            FitProfileFieldRegistry.profileScalarMetric("hrv_value")
        )
        assertEquals("hrv", FitProfileFieldRegistry.candidates["hrv_value"])
        assertEquals(FitProfileFieldRegistry.candidates.values.toSet(), FitProfileFieldRegistry.metricKeys)
        assertNull(FitProfileFieldRegistry.profileScalarMetric("unknown_profile_field"))
    }
}

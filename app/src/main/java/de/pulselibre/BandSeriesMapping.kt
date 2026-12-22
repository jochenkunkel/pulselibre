package de.pulselibre

/** Maps app dashboard measurements to their FIT/band series; kept in the app because DashboardMeasurement is UI/app. */
internal fun BandSeries.Companion.of(measurement: DashboardMeasurement): BandSeries? = when (measurement) {
    DashboardMeasurement.PULSE -> BandSeries.HEART_RATE
    DashboardMeasurement.OXYGEN -> BandSeries.SPO2
    DashboardMeasurement.STRESS -> BandSeries.STRESS
    DashboardMeasurement.RESPIRATION -> BandSeries.RESPIRATION
    DashboardMeasurement.RESTING_PULSE -> BandSeries.RESTING_HEART_RATE
    else -> null
}

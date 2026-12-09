package de.pulselibre.fit

import de.pulselibre.FitHistoricalObservations

/** Declarative Garmin profile-field mappings consumed by the offline FIT decoder. */
internal object FitProfileFieldRegistry {
    data class Scalar(
        val global: Int,
        val field: Int,
        val name: String,
        val baseType: Int,
        val scale: Double,
        val metric: FitHistoricalObservations.Metric
    )

    data class Mapping(
        val metric: FitHistoricalObservations.Metric,
        val baseType: Int,
        val divisor: Double = 1.0,
        val multiplier: Double = 1.0
    ) {
        fun scale(raw: Long): Double = raw.toDouble() * multiplier / divisor
    }

    val scalars = listOf(
        Scalar(371, 0, "hrv_value", 0x84, 128.0, FitHistoricalObservations.Metric.HRV),
        Scalar(370, 0, "hrv_weekly_average", 0x84, 128.0, FitHistoricalObservations.Metric.HRV_WEEKLY_AVERAGE),
        Scalar(370, 1, "hrv_last_night_average", 0x84, 128.0, FitHistoricalObservations.Metric.HRV_LAST_NIGHT_AVERAGE),
        Scalar(370, 2, "hrv_last_night_5_min_high", 0x84, 128.0, FitHistoricalObservations.Metric.HRV_LAST_NIGHT_5_MIN_HIGH),
        // #875: Garmin FIT SDK profile 21.223.0, hrv_status_summary fields 3-6 (owner decision 09.12.2026)
        Scalar(370, 3, "hrv_baseline_low_upper", 0x84, 128.0, FitHistoricalObservations.Metric.HRV_BASELINE_LOW_UPPER),
        Scalar(370, 4, "hrv_baseline_balanced_lower", 0x84, 128.0, FitHistoricalObservations.Metric.HRV_BASELINE_BALANCED_LOWER),
        Scalar(370, 5, "hrv_baseline_balanced_upper", 0x84, 128.0, FitHistoricalObservations.Metric.HRV_BASELINE_BALANCED_UPPER),
        Scalar(370, 6, "hrv_status", 0x00, 1.0, FitHistoricalObservations.Metric.HRV_STATUS),
        Scalar(211, 0, "resting_heart_rate", 0x02, 1.0, FitHistoricalObservations.Metric.RESTING_HEART_RATE),
        Scalar(211, 1, "current_day_resting_heart_rate", 0x02, 1.0, FitHistoricalObservations.Metric.CURRENT_DAY_RESTING_HEART_RATE),
        Scalar(55, 19, "active_calories", 0x84, 1.0, FitHistoricalObservations.Metric.ACTIVE_CALORIES),
        Scalar(55, 4, "active_time", 0x86, 1000.0, FitHistoricalObservations.Metric.ACTIVE_TIME),
        Scalar(55, 33, "moderate_activity_minutes", 0x84, 1.0, FitHistoricalObservations.Metric.MODERATE_ACTIVITY_MINUTES),
        Scalar(55, 34, "vigorous_activity_minutes", 0x84, 1.0, FitHistoricalObservations.Metric.VIGOROUS_ACTIVITY_MINUTES),
        Scalar(18, 16, "session_avg_heart_rate", 0x02, 1.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_HEART_RATE),
        Scalar(18, 17, "session_max_heart_rate", 0x02, 1.0, FitHistoricalObservations.Metric.ACTIVITY_MAX_HEART_RATE),
        Scalar(18, 11, "session_total_calories", 0x84, 1.0, FitHistoricalObservations.Metric.ACTIVITY_CALORIES),
        Scalar(18, 7, "session_total_elapsed_time", 0x86, 1000.0, FitHistoricalObservations.Metric.ACTIVITY_DURATION),
        Scalar(18, 5, "session_sport", 0x00, 1.0, FitHistoricalObservations.Metric.ACTIVITY_SPORT),
        Scalar(18, 6, "session_sub_sport", 0x00, 1.0, FitHistoricalObservations.Metric.ACTIVITY_SUB_SPORT),
        Scalar(470, 0, "sleep_disruption_severity", 0x00, 1.0, FitHistoricalObservations.Metric.SLEEP_DISRUPTION_SEVERITY),
        Scalar(471, 0, "sleep_disruption_overnight_severity", 0x00, 1.0, FitHistoricalObservations.Metric.SLEEP_DISRUPTION_OVERNIGHT_SEVERITY)
    )

    val scalarMetrics = scalars.associate { it.name to it.metric }
    val candidates = scalars.associate { it.name to it.metric.name.lowercase() }
    val metricKeys = candidates.values.toSet()

    val zeroIsStatus = setOf(
        FitHistoricalObservations.Metric.HRV,
        FitHistoricalObservations.Metric.HRV_WEEKLY_AVERAGE,
        FitHistoricalObservations.Metric.HRV_LAST_NIGHT_AVERAGE,
        FitHistoricalObservations.Metric.HRV_LAST_NIGHT_5_MIN_HIGH,
        FitHistoricalObservations.Metric.HRV_BASELINE_LOW_UPPER,
        FitHistoricalObservations.Metric.HRV_BASELINE_BALANCED_LOWER,
        FitHistoricalObservations.Metric.HRV_BASELINE_BALANCED_UPPER,
        FitHistoricalObservations.Metric.RESTING_HEART_RATE,
        FitHistoricalObservations.Metric.CURRENT_DAY_RESTING_HEART_RATE,
        FitHistoricalObservations.Metric.ACTIVITY_AVG_HEART_RATE,
        FitHistoricalObservations.Metric.ACTIVITY_MAX_HEART_RATE
    )

    fun profileScalarMetric(name: String): FitHistoricalObservations.Metric? = scalarMetrics[name]

    fun mapping(global: Int, field: Int): Mapping? = when (global) {
        GLOBAL_RECORD -> when (field) {
            3 -> Mapping(FitHistoricalObservations.Metric.HEART_RATE, baseType = 2) // uint8, bpm
            4 -> Mapping(FitHistoricalObservations.Metric.CADENCE, baseType = 2) // uint8, rpm; not step cadence
            5 -> Mapping(FitHistoricalObservations.Metric.DISTANCE, baseType = 6, divisor = 100.0) // uint32, m
            6 -> Mapping(FitHistoricalObservations.Metric.SPEED, baseType = 4, divisor = 1_000.0) // uint16, m/s
            7 -> Mapping(FitHistoricalObservations.Metric.POWER, baseType = 4) // uint16, W
            73 -> Mapping(FitHistoricalObservations.Metric.SPEED, baseType = 6, divisor = 1_000.0) // enhanced_speed
            else -> null
        }
        GLOBAL_MONITORING -> when (field) {
            27 -> Mapping(FitHistoricalObservations.Metric.HEART_RATE, baseType = 2)
            else -> null
        }
        else -> null
    }

    private const val GLOBAL_RECORD = 20
    private const val GLOBAL_MONITORING = 55
}

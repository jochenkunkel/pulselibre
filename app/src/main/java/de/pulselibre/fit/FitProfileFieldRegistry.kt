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
        val metric: FitHistoricalObservations.Metric,
        /** Array element to read; null for a plain scalar field. */
        val index: Int? = null,
        /** #875 K8: profile offset, value = raw / scale - offset (e.g. enhanced altitude: scale 5, offset 500). */
        val offset: Double = 0.0
    )

    data class Mapping(
        val metric: FitHistoricalObservations.Metric,
        val baseType: Int,
        val divisor: Double = 1.0,
        val multiplier: Double = 1.0,
        val offset: Double = 0.0
    ) {
        fun scale(raw: Long): Double = raw.toDouble() * multiplier / divisor - offset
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
        // #875 K6: Garmin FIT SDK profile 21.223.0 (owner decision 09.12.2026)
        Scalar(18, 8, "activity_timer_time", 0x86, 1000.0, FitHistoricalObservations.Metric.ACTIVITY_TIMER_TIME),
        Scalar(18, 9, "activity_distance", 0x86, 100.0, FitHistoricalObservations.Metric.ACTIVITY_DISTANCE),
        Scalar(18, 124, "activity_avg_speed", 0x86, 1000.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_SPEED),
        Scalar(18, 24, "activity_training_effect", 0x02, 10.0, FitHistoricalObservations.Metric.ACTIVITY_TRAINING_EFFECT),
        Scalar(18, 137, "activity_anaerobic_training_effect", 0x02, 10.0, FitHistoricalObservations.Metric.ACTIVITY_ANAEROBIC_TRAINING_EFFECT),
        Scalar(18, 196, "activity_metabolic_calories", 0x84, 1.0, FitHistoricalObservations.Metric.ACTIVITY_METABOLIC_CALORIES),
        Scalar(18, 26, "activity_lap_count", 0x84, 1.0, FitHistoricalObservations.Metric.ACTIVITY_LAP_COUNT),
        Scalar(470, 0, "sleep_disruption_severity", 0x00, 1.0, FitHistoricalObservations.Metric.SLEEP_DISRUPTION_SEVERITY),
        Scalar(471, 0, "sleep_disruption_overnight_severity", 0x00, 1.0, FitHistoricalObservations.Metric.SLEEP_DISRUPTION_OVERNIGHT_SEVERITY),
        // #875 K2–K5: Garmin FIT SDK profile 21.223.0 (owner decision 09.12.2026)
        Scalar(103, 1, "monitoring_info_activity_type_0", 0x00, 1.0, FitHistoricalObservations.Metric.MONITORING_INFO_ACTIVITY_TYPE_0, index = 0),
        Scalar(103, 1, "monitoring_info_activity_type_1", 0x00, 1.0, FitHistoricalObservations.Metric.MONITORING_INFO_ACTIVITY_TYPE_1, index = 1),
        Scalar(103, 1, "monitoring_info_activity_type_2", 0x00, 1.0, FitHistoricalObservations.Metric.MONITORING_INFO_ACTIVITY_TYPE_2, index = 2),
        Scalar(103, 3, "monitoring_info_cycles_to_distance_0", 0x84, 5000.0, FitHistoricalObservations.Metric.MONITORING_INFO_CYCLES_TO_DISTANCE_0, index = 0),
        Scalar(103, 3, "monitoring_info_cycles_to_distance_1", 0x84, 5000.0, FitHistoricalObservations.Metric.MONITORING_INFO_CYCLES_TO_DISTANCE_1, index = 1),
        Scalar(103, 3, "monitoring_info_cycles_to_distance_2", 0x84, 5000.0, FitHistoricalObservations.Metric.MONITORING_INFO_CYCLES_TO_DISTANCE_2, index = 2),
        Scalar(103, 4, "monitoring_info_cycles_to_calories_0", 0x84, 5000.0, FitHistoricalObservations.Metric.MONITORING_INFO_CYCLES_TO_CALORIES_0, index = 0),
        Scalar(103, 4, "monitoring_info_cycles_to_calories_1", 0x84, 5000.0, FitHistoricalObservations.Metric.MONITORING_INFO_CYCLES_TO_CALORIES_1, index = 1),
        Scalar(103, 4, "monitoring_info_cycles_to_calories_2", 0x84, 5000.0, FitHistoricalObservations.Metric.MONITORING_INFO_CYCLES_TO_CALORIES_2, index = 2),
        Scalar(103, 5, "monitoring_info_resting_metabolic_rate", 0x84, 1.0, FitHistoricalObservations.Metric.MONITORING_INFO_RESTING_METABOLIC_RATE),
        Scalar(55, 2, "monitoring_distance", 0x86, 100.0, FitHistoricalObservations.Metric.MONITORING_DISTANCE),
        Scalar(55, 29, "monitoring_duration", 0x84, 1.0, FitHistoricalObservations.Metric.MONITORING_DURATION),
        Scalar(216, 2, "time_in_hr_zone_0", 0x86, 1000.0, FitHistoricalObservations.Metric.TIME_IN_HR_ZONE_0, index = 0),
        Scalar(216, 2, "time_in_hr_zone_1", 0x86, 1000.0, FitHistoricalObservations.Metric.TIME_IN_HR_ZONE_1, index = 1),
        Scalar(216, 2, "time_in_hr_zone_2", 0x86, 1000.0, FitHistoricalObservations.Metric.TIME_IN_HR_ZONE_2, index = 2),
        Scalar(216, 2, "time_in_hr_zone_3", 0x86, 1000.0, FitHistoricalObservations.Metric.TIME_IN_HR_ZONE_3, index = 3),
        Scalar(216, 2, "time_in_hr_zone_4", 0x86, 1000.0, FitHistoricalObservations.Metric.TIME_IN_HR_ZONE_4, index = 4),
        Scalar(216, 2, "time_in_hr_zone_5", 0x86, 1000.0, FitHistoricalObservations.Metric.TIME_IN_HR_ZONE_5, index = 5),
        Scalar(216, 2, "time_in_hr_zone_6", 0x86, 1000.0, FitHistoricalObservations.Metric.TIME_IN_HR_ZONE_6, index = 6),
        Scalar(216, 6, "hr_zone_high_boundary_0", 0x02, 1.0, FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_0, index = 0),
        Scalar(216, 6, "hr_zone_high_boundary_1", 0x02, 1.0, FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_1, index = 1),
        Scalar(216, 6, "hr_zone_high_boundary_2", 0x02, 1.0, FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_2, index = 2),
        Scalar(216, 6, "hr_zone_high_boundary_3", 0x02, 1.0, FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_3, index = 3),
        Scalar(216, 6, "hr_zone_high_boundary_4", 0x02, 1.0, FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_4, index = 4),
        Scalar(216, 6, "hr_zone_high_boundary_5", 0x02, 1.0, FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_5, index = 5),
        Scalar(216, 10, "zone_hr_calc_type", 0x00, 1.0, FitHistoricalObservations.Metric.ZONE_HR_CALC_TYPE),
        Scalar(216, 11, "zone_max_heart_rate", 0x02, 1.0, FitHistoricalObservations.Metric.ZONE_MAX_HEART_RATE),
        Scalar(216, 12, "zone_resting_heart_rate", 0x02, 1.0, FitHistoricalObservations.Metric.ZONE_RESTING_HEART_RATE),
        Scalar(216, 13, "zone_threshold_heart_rate", 0x02, 1.0, FitHistoricalObservations.Metric.ZONE_THRESHOLD_HEART_RATE),
        Scalar(216, 14, "zone_power_calc_type", 0x00, 1.0, FitHistoricalObservations.Metric.ZONE_POWER_CALC_TYPE),
        Scalar(216, 15, "zone_functional_threshold_power", 0x84, 1.0, FitHistoricalObservations.Metric.ZONE_FUNCTIONAL_THRESHOLD_POWER),
        Scalar(346, 0, "sleep_assessment_combined_awake_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_COMBINED_AWAKE_SCORE),
        Scalar(346, 1, "sleep_assessment_awake_time_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_AWAKE_TIME_SCORE),
        Scalar(346, 2, "sleep_assessment_awakenings_count_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_AWAKENINGS_COUNT_SCORE),
        Scalar(346, 3, "sleep_assessment_deep_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_DEEP_SCORE),
        Scalar(346, 4, "sleep_assessment_duration_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_DURATION_SCORE),
        Scalar(346, 5, "sleep_assessment_light_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_LIGHT_SCORE),
        Scalar(346, 6, "sleep_assessment_overall_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_OVERALL_SCORE),
        Scalar(346, 7, "sleep_assessment_quality_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_QUALITY_SCORE),
        Scalar(346, 8, "sleep_assessment_recovery_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_RECOVERY_SCORE),
        Scalar(346, 9, "sleep_assessment_rem_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_REM_SCORE),
        Scalar(346, 10, "sleep_assessment_restlessness_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_RESTLESSNESS_SCORE),
        Scalar(346, 14, "sleep_assessment_interruptions_score", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_INTERRUPTIONS_SCORE),
        Scalar(346, 11, "sleep_assessment_awakenings", 0x02, 1.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_AWAKENINGS),
        Scalar(346, 15, "sleep_assessment_average_stress", 0x84, 100.0, FitHistoricalObservations.Metric.SLEEP_ASSESSMENT_AVERAGE_STRESS),
        // #875 K7: session 18 extras and lap 19 (Garmin FIT SDK profile 21.223.0, owner decision 09.12.2026)
        Scalar(18, 22, "session_total_ascent", 0x84, 1.0, FitHistoricalObservations.Metric.ACTIVITY_TOTAL_ASCENT),
        Scalar(18, 23, "session_total_descent", 0x84, 1.0, FitHistoricalObservations.Metric.ACTIVITY_TOTAL_DESCENT),
        Scalar(18, 18, "session_avg_cadence", 0x02, 1.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_CADENCE),
        Scalar(18, 19, "session_max_cadence", 0x02, 1.0, FitHistoricalObservations.Metric.ACTIVITY_MAX_CADENCE),
        Scalar(18, 125, "session_enhanced_max_speed", 0x86, 1000.0, FitHistoricalObservations.Metric.ACTIVITY_MAX_SPEED),
        Scalar(18, 59, "session_total_moving_time", 0x86, 1000.0, FitHistoricalObservations.Metric.ACTIVITY_MOVING_TIME),
        Scalar(18, 194, "session_avg_spo2", 0x02, 1.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_SPO2),
        Scalar(18, 195, "session_avg_stress", 0x02, 1.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_STRESS),
        Scalar(18, 169, "session_enhanced_avg_respiration_rate", 0x84, 100.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_RESPIRATION_RATE),
        Scalar(18, 170, "session_enhanced_max_respiration_rate", 0x84, 100.0, FitHistoricalObservations.Metric.ACTIVITY_MAX_RESPIRATION_RATE),
        Scalar(18, 197, "session_sdrr_hrv", 0x02, 1.0, FitHistoricalObservations.Metric.ACTIVITY_SDRR_HRV),
        Scalar(18, 198, "session_rmssd_hrv", 0x02, 1.0, FitHistoricalObservations.Metric.ACTIVITY_RMSSD_HRV),
        Scalar(18, 134, "session_avg_step_length", 0x84, 10.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_STEP_LENGTH),
        Scalar(18, 10, "session_total_cycles", 0x86, 1.0, FitHistoricalObservations.Metric.ACTIVITY_TOTAL_CYCLES),
        Scalar(19, 2, "lap_start_time", 0x86, 1.0, FitHistoricalObservations.Metric.LAP_START_TIME),
        Scalar(19, 7, "lap_total_elapsed_time", 0x86, 1000.0, FitHistoricalObservations.Metric.LAP_ELAPSED_TIME),
        Scalar(19, 8, "lap_total_timer_time", 0x86, 1000.0, FitHistoricalObservations.Metric.LAP_TIMER_TIME),
        Scalar(19, 9, "lap_total_distance", 0x86, 100.0, FitHistoricalObservations.Metric.LAP_DISTANCE),
        Scalar(19, 11, "lap_total_calories", 0x84, 1.0, FitHistoricalObservations.Metric.LAP_CALORIES),
        Scalar(19, 15, "lap_avg_heart_rate", 0x02, 1.0, FitHistoricalObservations.Metric.LAP_AVG_HEART_RATE),
        Scalar(19, 16, "lap_max_heart_rate", 0x02, 1.0, FitHistoricalObservations.Metric.LAP_MAX_HEART_RATE),
        Scalar(19, 17, "lap_avg_cadence", 0x02, 1.0, FitHistoricalObservations.Metric.LAP_AVG_CADENCE),
        Scalar(19, 110, "lap_enhanced_avg_speed", 0x86, 1000.0, FitHistoricalObservations.Metric.LAP_AVG_SPEED),
        Scalar(19, 21, "lap_total_ascent", 0x84, 1.0, FitHistoricalObservations.Metric.LAP_TOTAL_ASCENT),
        Scalar(19, 22, "lap_total_descent", 0x84, 1.0, FitHistoricalObservations.Metric.LAP_TOTAL_DESCENT),
        // #875 K8: altitude, lap max speed, lap metabolic calories and cycles (Garmin FIT SDK profile 21.223.0,
        // owner decision 09.12.2026)
        Scalar(18, 126, "session_enhanced_avg_altitude", 0x86, 5.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_ALTITUDE, offset = 500.0),
        Scalar(18, 127, "session_enhanced_min_altitude", 0x86, 5.0, FitHistoricalObservations.Metric.ACTIVITY_MIN_ALTITUDE, offset = 500.0),
        Scalar(18, 128, "session_enhanced_max_altitude", 0x86, 5.0, FitHistoricalObservations.Metric.ACTIVITY_MAX_ALTITUDE, offset = 500.0),
        Scalar(19, 113, "lap_enhanced_min_altitude", 0x86, 5.0, FitHistoricalObservations.Metric.LAP_MIN_ALTITUDE, offset = 500.0),
        Scalar(19, 114, "lap_enhanced_max_altitude", 0x86, 5.0, FitHistoricalObservations.Metric.LAP_MAX_ALTITUDE, offset = 500.0),
        Scalar(19, 111, "lap_enhanced_max_speed", 0x86, 1000.0, FitHistoricalObservations.Metric.LAP_MAX_SPEED),
        Scalar(19, 155, "lap_metabolic_calories", 0x84, 1.0, FitHistoricalObservations.Metric.LAP_METABOLIC_CALORIES),
        Scalar(19, 10, "lap_total_cycles", 0x86, 1.0, FitHistoricalObservations.Metric.LAP_TOTAL_CYCLES),
        // #875 K11: activity fields explicitly defined by Garmin FIT Profile 21.223.0.
        Scalar(18, 20, "session_avg_power", 0x84, 1.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_POWER),
        Scalar(18, 21, "session_max_power", 0x84, 1.0, FitHistoricalObservations.Metric.ACTIVITY_MAX_POWER),
        Scalar(18, 35, "session_training_stress_score", 0x84, 10.0, FitHistoricalObservations.Metric.ACTIVITY_TRAINING_STRESS_SCORE),
        Scalar(18, 42, "session_avg_stroke_distance", 0x84, 100.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_STROKE_DISTANCE),
        Scalar(18, 57, "session_avg_temperature", 0x01, 1.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_TEMPERATURE),
        Scalar(18, 58, "session_max_temperature", 0x01, 1.0, FitHistoricalObservations.Metric.ACTIVITY_MAX_TEMPERATURE),
        Scalar(18, 92, "session_avg_fractional_cadence", 0x02, 128.0, FitHistoricalObservations.Metric.ACTIVITY_AVG_FRACTIONAL_CADENCE),
        Scalar(18, 93, "session_max_fractional_cadence", 0x02, 128.0, FitHistoricalObservations.Metric.ACTIVITY_MAX_FRACTIONAL_CADENCE),
        Scalar(18, 150, "session_min_temperature", 0x01, 1.0, FitHistoricalObservations.Metric.ACTIVITY_MIN_TEMPERATURE),
        // #875 K12: lap fields explicitly defined by Garmin FIT Profile 21.223.0.
        Scalar(19, 12, "lap_total_fat_calories", 0x84, 1.0, FitHistoricalObservations.Metric.LAP_TOTAL_FAT_CALORIES),
        Scalar(19, 18, "lap_max_cadence", 0x02, 1.0, FitHistoricalObservations.Metric.LAP_MAX_CADENCE),
        Scalar(19, 37, "lap_avg_stroke_distance", 0x84, 100.0, FitHistoricalObservations.Metric.LAP_AVG_STROKE_DISTANCE),
        Scalar(19, 50, "lap_avg_temperature", 0x01, 1.0, FitHistoricalObservations.Metric.LAP_AVG_TEMPERATURE),
        Scalar(19, 51, "lap_max_temperature", 0x01, 1.0, FitHistoricalObservations.Metric.LAP_MAX_TEMPERATURE),
        Scalar(19, 52, "lap_total_moving_time", 0x86, 1000.0, FitHistoricalObservations.Metric.LAP_MOVING_TIME),
        Scalar(19, 70, "lap_active_time", 0x86, 1000.0, FitHistoricalObservations.Metric.LAP_ACTIVE_TIME),
        Scalar(19, 80, "lap_avg_fractional_cadence", 0x02, 128.0, FitHistoricalObservations.Metric.LAP_AVG_FRACTIONAL_CADENCE),
        Scalar(19, 81, "lap_max_fractional_cadence", 0x02, 128.0, FitHistoricalObservations.Metric.LAP_MAX_FRACTIONAL_CADENCE),
        Scalar(19, 90, "lap_avg_strokes_per_length", 0x84, 10.0, FitHistoricalObservations.Metric.LAP_AVG_STROKES_PER_LENGTH),
        Scalar(19, 112, "lap_enhanced_avg_altitude", 0x86, 5.0, FitHistoricalObservations.Metric.LAP_AVG_ALTITUDE, offset = 500.0),
        Scalar(19, 120, "lap_avg_step_length", 0x84, 10.0, FitHistoricalObservations.Metric.LAP_AVG_STEP_LENGTH),
        Scalar(19, 124, "lap_min_temperature", 0x01, 1.0, FitHistoricalObservations.Metric.LAP_MIN_TEMPERATURE),
        Scalar(19, 136, "lap_enhanced_avg_respiration_rate", 0x84, 100.0, FitHistoricalObservations.Metric.LAP_AVG_RESPIRATION_RATE),
        Scalar(19, 137, "lap_enhanced_max_respiration_rate", 0x84, 100.0, FitHistoricalObservations.Metric.LAP_MAX_RESPIRATION_RATE),
        Scalar(412, 0, "nap_start_time", 0x86, 1.0, FitHistoricalObservations.Metric.NAP_START_TIME),
        Scalar(412, 2, "nap_end_time", 0x86, 1.0, FitHistoricalObservations.Metric.NAP_END_TIME),
        Scalar(412, 4, "nap_feedback", 0x00, 1.0, FitHistoricalObservations.Metric.NAP_FEEDBACK),
        Scalar(412, 5, "nap_is_deleted", 0x00, 1.0, FitHistoricalObservations.Metric.NAP_IS_DELETED),
        Scalar(412, 6, "nap_source", 0x00, 1.0, FitHistoricalObservations.Metric.NAP_SOURCE)
    )

    val scalarMetrics = scalars.associate { it.name to it.metric }
    val candidates = scalars.associate { it.name to it.metric.name.lowercase() }
    val metricKeys = candidates.values.toSet()
    private val decodedScalarBaseTypes = scalars.filter { it.index == null }
        .associate { (it.global to it.field) to (it.baseType and 0x1f) }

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
        FitHistoricalObservations.Metric.ACTIVITY_MAX_HEART_RATE,
        FitHistoricalObservations.Metric.LAP_AVG_HEART_RATE,
        FitHistoricalObservations.Metric.LAP_MAX_HEART_RATE,
        FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_0,
        FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_1,
        FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_2,
        FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_3,
        FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_4,
        FitHistoricalObservations.Metric.HR_ZONE_HIGH_BOUNDARY_5,
        FitHistoricalObservations.Metric.ZONE_MAX_HEART_RATE,
        FitHistoricalObservations.Metric.ZONE_RESTING_HEART_RATE,
        FitHistoricalObservations.Metric.ZONE_THRESHOLD_HEART_RATE
    )

    /** #875 K8: altitude may lie below sea level; every other profile scalar stays non-negative. */
    val mayBeNegative = setOf(
        FitHistoricalObservations.Metric.ACTIVITY_AVG_ALTITUDE,
        FitHistoricalObservations.Metric.ACTIVITY_MIN_ALTITUDE,
        FitHistoricalObservations.Metric.ACTIVITY_MAX_ALTITUDE,
        FitHistoricalObservations.Metric.LAP_MIN_ALTITUDE,
        FitHistoricalObservations.Metric.LAP_MAX_ALTITUDE,
        FitHistoricalObservations.Metric.LAP_AVG_ALTITUDE,
        FitHistoricalObservations.Metric.ACTIVITY_AVG_TEMPERATURE,
        FitHistoricalObservations.Metric.ACTIVITY_MAX_TEMPERATURE,
        FitHistoricalObservations.Metric.ACTIVITY_MIN_TEMPERATURE,
        FitHistoricalObservations.Metric.LAP_AVG_TEMPERATURE,
        FitHistoricalObservations.Metric.LAP_MAX_TEMPERATURE,
        FitHistoricalObservations.Metric.LAP_MIN_TEMPERATURE
    )

    fun profileScalarMetric(name: String): FitHistoricalObservations.Metric? = scalarMetrics[name]

    /** Base type for a profile scalar handled by the semantic decoder. Indexed array fields are checked separately. */
    fun decodedScalarBaseType(global: Int, field: Int): Int? =
        decodedScalarBaseTypes[global to field]

    fun mapping(global: Int, field: Int): Mapping? = when (global) {
        GLOBAL_RECORD -> when (field) {
            3 -> Mapping(FitHistoricalObservations.Metric.HEART_RATE, baseType = 2) // uint8, bpm
            4 -> Mapping(FitHistoricalObservations.Metric.CADENCE, baseType = 2) // uint8, rpm; not step cadence
            5 -> Mapping(FitHistoricalObservations.Metric.DISTANCE, baseType = 6, divisor = 100.0) // uint32, m
            6 -> Mapping(FitHistoricalObservations.Metric.SPEED, baseType = 4, divisor = 1_000.0) // uint16, m/s
            7 -> Mapping(FitHistoricalObservations.Metric.POWER, baseType = 4) // uint16, W
            73 -> Mapping(FitHistoricalObservations.Metric.SPEED, baseType = 6, divisor = 1_000.0) // enhanced_speed
            // Garmin FIT Profile 21.223.0: preserve the fractional cadence as a separate field-provenant component.
            53 -> Mapping(FitHistoricalObservations.Metric.CADENCE_FRACTION, baseType = 2, divisor = 128.0)
            // Enhanced altitude is uint32, scale 5, offset 500 m.
            78 -> Mapping(FitHistoricalObservations.Metric.ALTITUDE, baseType = 6, divisor = 5.0, offset = 500.0)
            // Enhanced respiration rate is uint16, scale 100 breaths/min.
            108 -> Mapping(FitHistoricalObservations.Metric.RESPIRATION, baseType = 4, divisor = 100.0)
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

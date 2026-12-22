package de.pulselibre

/**
 * Band (FIT) series a day dialog can show next to live values. Keys and units are the canonical FIT decoder
 * contract of #696 (Garmin profile 21.222.0); status codes never reach these metrics. Respiration is rounded to
 * whole breaths/min for the chart only.
 *
 * This is deliberately a source-specific (FIT band) series contract, not a hardware-neutral measurement type;
 * it therefore belongs to the Android-free cirqa/FIT module, while the app keeps the DashboardMeasurement mapping.
 */
enum class BandSeries(val metric: String, val unit: String, val range: IntRange) {
    HEART_RATE("heart_rate", "bpm", 1..240),
    SPO2("spo2", "percent", 1..100),
    STRESS("stress", "device_scale", 1..100),
    RESPIRATION("respiration", "breaths/min", 1..100),
    // #1050: FIT 211/1 (profile: "RHR for today only"); on 13/13 owner days its last value equalled the live
    // resting pulse (service 6), unlike the 7-day average 211/0. Never mixed with 211/0.
    RESTING_HEART_RATE("current_day_resting_heart_rate", "bpm", 1..240);

    companion object
}

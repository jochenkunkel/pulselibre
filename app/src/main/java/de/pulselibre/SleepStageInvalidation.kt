package de.pulselibre

/** App/UI cache invalidation for sleep-stage imports; the pure analysis object lives in wearable-core. */
internal object SleepStageInvalidation {
    private val CARD_METRICS = setOf(
        SleepStages.METRIC, "heart_rate", "spo2", "respiration", "hrv_last_night_average", "skin_temperature_deviation"
    )
    private val CARD_MESSAGES = setOf(
        BandSleepAssessment.MSG_ASSESSMENT, BandSleepAssessment.MSG_WINDOW, BandSleepAssessment.MSG_RESTLESS
    )

    fun invalidate() = SleepCardCache.invalidate()

    /** FIT import/replay uses the decoded projection and retained raw sleep messages after the SQLite commit. */
    fun invalidateIfChanged(metrics: Iterable<String>, globalMessages: Iterable<Int> = emptyList()) {
        if (metrics.any { it.lowercase() in CARD_METRICS } || globalMessages.any { it in CARD_MESSAGES }) invalidate()
    }
}

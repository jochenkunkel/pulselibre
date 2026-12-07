package de.pulselibre

/**
 * Resting pulse is one value per day. The band repeats it in every live heart-rate packet, so History would otherwise
 * count thousands of identical readings. Per local day the band's FIT daily value (211/1) wins; a day without one keeps its
 * last live value, counted in [Result.liveDays] so the card can name the source. Stored data is never changed.
 */
internal object RestingPulseDaily {
    const val DAY_MS = 86_400_000L
    val METRICS: Set<String> = HistoryMetricCatalog.SPECS.first { it.key == "resting_heart_rate" }.metrics
    /** FIT 211/1, the band's value for the day. 211/0 `resting_heart_rate` is a 7-day average (#1016) and is no day value. */
    const val BAND_DAY_METRIC = "current_day_resting_heart_rate"
    const val LIVE_METRIC = "resting_bpm"
    /** Metrics that may become a day point; the 7-day average never does. */
    val DAY_SOURCES: Set<String> = setOf(BAND_DAY_METRIC, LIVE_METRIC)

    data class Candidate(val timeMs: Long, val value: Double, val band: Boolean)
    data class Result(val picks: List<Candidate>, val liveDays: Int)

    fun pick(candidates: List<Candidate>, offsetMs: Long): Result {
        val picks = candidates.filter { it.value.isFinite() }
            .groupBy { Math.floorDiv(it.timeMs + offsetMs, DAY_MS) }
            .toSortedMap().values.map { day ->
                (day.filter { it.band }.takeIf { it.isNotEmpty() } ?: day).maxBy { it.timeMs }
            }
        return Result(picks, picks.count { !it.band })
    }
}

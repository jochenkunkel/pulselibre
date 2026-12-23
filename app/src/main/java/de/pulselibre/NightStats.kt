package de.pulselibre

import android.content.Context
import java.time.Instant

/**
 * #1016: night values of the band inside the sleep window [startMs, endMs) of [BandSleepAssessment]: average heart
 * rate, SpO₂ average/minimum, respiration average/minimum. The band's own night summaries (HRV last-night average,
 * skin-temperature deviation) are taken from the newest record written up to [SUMMARY_GRACE_MS] after waking.
 * Only stored band values are used; implausible ones are dropped, an empty series gives null.
 */
object NightStats {
    const val SUMMARY_GRACE_MS = NightStatsCore.SUMMARY_GRACE_MS

    /** Pure computation delegates to the Android-free core; type remains [NightStatsCore.Stats]. */
    fun compute(start: Long, end: Long, heartRate: List<Pair<Long, Double>>, spo2: List<Pair<Long, Double>>,
                respiration: List<Pair<Long, Double>>, hrv: List<Pair<Long, Double>>, skinTemp: List<Pair<Long, Double>>):
        NightStatsCore.Stats = NightStatsCore.compute(start, end, heartRate, spo2, respiration, hrv, skinTemp)

    /** Reads the band series once for all given nights. */
    fun read(context: Context, nights: List<BandSleepAssessment.Night>): Map<Long, NightStatsCore.Stats> {
        if (nights.isEmpty()) return emptyMap()
        val from = nights.minOf { it.startMs }; val to = nights.maxOf { it.endMs } + SUMMARY_GRACE_MS
        val observations = runCatching {
            val page = HistoricalObservationRepository(context).read(HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(from),
                endExclusive = Instant.ofEpochMilli(to),
                limit = 5_000,
                source = HistoricalObservationSource.FIT,
                metrics = FIT_METRICS
            ))
            // Until the adapter can pin multiple pages to one projection version, retain the previous complete
            // projection path for unusually dense multi-night ranges instead of combining unpinned pages.
            if (page.next == null) CrossFileDuplicates.countOnce(page.observations) else null
        }.getOrNull()
        if (observations != null) {
            val series = observations.groupBy { it.metric }.mapValues { (_, rows) ->
                rows.map { it.measuredAt.toEpochMilli() to it.value }
            }
            return summarize(nights) { metric -> series[metric].orEmpty() }
        }
        val projection = readBandProjectionOrNull(
            DatabaseBandProjectionReadPort(context),
            BandProjectionReadRequest(from, to, FIT_METRICS)
        ) ?: return emptyMap()
        return summarize(nights) { metric -> projection[metric].orEmpty() }
    }

    private fun summarize(
        nights: List<BandSleepAssessment.Night>,
        series: (String) -> List<Pair<Long, Double>>
    ): Map<Long, NightStatsCore.Stats> {
        val hr = series("heart_rate"); val o2 = series("spo2"); val rr = series("respiration")
        val hrv = series("hrv_last_night_average"); val skin = series("skin_temperature_deviation")
        return nights.associate { n -> n.startMs to NightStatsCore.compute(n.startMs, n.endMs, hr, o2, rr, hrv, skin) }
    }

    private val FIT_METRICS = setOf(
        "heart_rate", "spo2", "respiration", "hrv_last_night_average", "skin_temperature_deviation"
    )
}

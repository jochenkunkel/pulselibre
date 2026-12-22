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
    const val SUMMARY_GRACE_MS = 3L * 3_600_000L

    data class Stats(
        val avgHeartRate: Double?,
        val avgSpo2: Double?, val minSpo2: Double?,
        val avgRespiration: Double?, val minRespiration: Double?,
        val hrvLastNight: Double?,
        val skinTempDeviation: Double?
    ) {
        val isEmpty get() = listOf(avgHeartRate, avgSpo2, avgRespiration, hrvLastNight, skinTempDeviation).all { it == null }
    }

    private fun inWindow(points: List<Pair<Long, Double>>, start: Long, end: Long, range: ClosedFloatingPointRange<Double>) =
        points.filter { it.first in start until end && it.second.isFinite() && it.second in range }.map { it.second }

    /** Pure computation from (time, value) series. */
    fun compute(start: Long, end: Long, heartRate: List<Pair<Long, Double>>, spo2: List<Pair<Long, Double>>,
                respiration: List<Pair<Long, Double>>, hrv: List<Pair<Long, Double>>, skinTemp: List<Pair<Long, Double>>): Stats {
        val hr = inWindow(heartRate, start, end, 25.0..240.0)
        val o2 = inWindow(spo2, start, end, 50.0..100.0)
        val rr = inWindow(respiration, start, end, 1.0..60.0)
        fun summary(s: List<Pair<Long, Double>>, range: ClosedFloatingPointRange<Double>) =
            s.filter { it.first in start until end + SUMMARY_GRACE_MS && it.second.isFinite() && it.second in range }
                .maxByOrNull { it.first }?.second
        return Stats(
            hr.takeIf { it.isNotEmpty() }?.average(),
            o2.takeIf { it.isNotEmpty() }?.average(), o2.minOrNull(),
            rr.takeIf { it.isNotEmpty() }?.average(), rr.minOrNull(),
            summary(hrv, 1.0..300.0), summary(skinTemp, -10.0..10.0))
    }

    /** Reads the band series once for all given nights. */
    fun read(
        context: Context,
        nights: List<BandSleepAssessment.Night>,
        bandProjectionReadPort: BandProjectionReadPort = DatabaseBandProjectionReadPort(context)
    ): Map<Long, Stats> {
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
            bandProjectionReadPort,
            BandProjectionReadRequest(from, to, FIT_METRICS)
        ) ?: return emptyMap()
        return summarize(nights) { metric -> projection[metric].orEmpty() }
    }

    private fun summarize(
        nights: List<BandSleepAssessment.Night>,
        series: (String) -> List<Pair<Long, Double>>
    ): Map<Long, Stats> {
        val hr = series("heart_rate"); val o2 = series("spo2"); val rr = series("respiration")
        val hrv = series("hrv_last_night_average"); val skin = series("skin_temperature_deviation")
        return nights.associate { n -> n.startMs to compute(n.startMs, n.endMs, hr, o2, rr, hrv, skin) }
    }

    private val FIT_METRICS = setOf(
        "heart_rate", "spo2", "respiration", "hrv_last_night_average", "skin_temperature_deviation"
    )
}

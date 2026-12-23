package de.pulselibre

/**
 * Pure night summary calculation extracted from the Android reader (#1016). Only stored values inside the sleep
 * window (and the documented summary grace window) are used; implausible/missing values are skipped, never invented.
 */
object NightStatsCore {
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

    fun compute(
        start: Long, end: Long,
        heartRate: List<Pair<Long, Double>>, spo2: List<Pair<Long, Double>>,
        respiration: List<Pair<Long, Double>>, hrv: List<Pair<Long, Double>>, skinTemp: List<Pair<Long, Double>>,
    ): Stats {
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
            summary(hrv, 1.0..300.0), summary(skinTemp, -10.0..10.0),
        )
    }
}

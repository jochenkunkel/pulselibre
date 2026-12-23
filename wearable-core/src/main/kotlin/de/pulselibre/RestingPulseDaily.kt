package de.pulselibre

import java.time.Instant
import java.time.ZoneId

/**
 * Resting pulse is one value per day. The band repeats it in every live heart-rate packet, so History would otherwise
 * count thousands of identical readings. Per local day the band's FIT daily value (211/1) wins; a day without one keeps its
 * last live value, counted in [Result.liveDays] so the card can name the source. Stored data is never changed.
 */
object RestingPulseDaily {
    const val DAY_MS = 86_400_000L
    /**
     * One candidate for the day's resting value. [preferred] marks the FIT 211/1 daily value, which wins over
     * fallback sources for the same local day; storage metric keys stay outside this pure calculation.
     */
    data class Candidate(val timeMs: Long, val value: Double, val preferred: Boolean)
    data class Result(val picks: List<Candidate>, val liveDays: Int)

    fun pick(candidates: List<Candidate>, offsetMs: Long): Result {
        return pickByDay(candidates) { Math.floorDiv(it.timeMs + offsetMs, DAY_MS) }
    }

    fun pick(candidates: List<Candidate>, zone: ZoneId): Result = pickByDay(candidates) {
        Instant.ofEpochMilli(it.timeMs).atZone(zone).toLocalDate().toEpochDay()
    }

    private fun pickByDay(candidates: List<Candidate>, dayOf: (Candidate) -> Long): Result {
        val picks = candidates.filter { it.value.isFinite() }
            .groupBy(dayOf)
            .toSortedMap().values.map { day ->
                (day.filter { it.preferred }.takeIf { it.isNotEmpty() } ?: day).maxBy { it.timeMs }
            }
        return Result(picks, picks.count { !it.preferred })
    }
}

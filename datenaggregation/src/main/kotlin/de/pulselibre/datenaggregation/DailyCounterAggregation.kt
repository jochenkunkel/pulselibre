package de.pulselibre.datenaggregation

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Android-free daily aggregation for cumulative day counters whose reset semantics are explicit.
 *
 * [Reset.LOCAL_MIDNIGHT] models the evidenced Garmin/CIRQA FIT monitoring behavior: a record stamped
 * exactly at local midnight carries the finished previous day's counter, a counter that decreases
 * within one local day makes that day non-monotonic (callers must not show a total), and per-group
 * (for example activity-type) last values are summed. Missing days are absent, never zero. Other
 * devices/models must not be given this reset rule unless the same semantics are evidenced; they
 * can keep using the generic [DailySeriesAggregation] rule or add an explicit own policy.
 */
object DailyCounterAggregation {
    enum class Reset { LOCAL_MIDNIGHT }

    data class Sample(val timeMs: Long, val groupKey: Int, val value: Double)

    data class DayTotal(
        val day: LocalDate,
        val total: Double,
        val groupCount: Int,
        val monotonic: Boolean,
        /** True only when the closing record at the next local midnight exists for every observed group. */
        val closed: Boolean = false,
        /**
         * True only when the closing record stamped exactly at this day's local midnight exists for
         * every group observed on this day, proving the counter started at this local-calendar boundary.
         */
        val startClosed: Boolean = false,
    )

    /** Local day of a counter record; exactly 00:00:00.000 is the closing record of the previous day. */
    fun dayOf(timeMs: Long, zone: ZoneId): LocalDate {
        val local = Instant.ofEpochMilli(timeMs).atZone(zone)
        return if (local.toLocalTime() == LocalTime.MIDNIGHT) local.toLocalDate().minusDays(1)
        else local.toLocalDate()
    }

    fun totals(samples: List<Sample>, zone: ZoneId, reset: Reset): Map<LocalDate, DayTotal> {
        check(reset == Reset.LOCAL_MIDNIGHT)
        val valid = samples.filter { it.value.isFinite() && it.value >= 0.0 }
        val midnightGroups = valid
            .filter { Instant.ofEpochMilli(it.timeMs).atZone(zone).toLocalTime() == LocalTime.MIDNIGHT }
            .groupBy { Instant.ofEpochMilli(it.timeMs).atZone(zone).toLocalDate() }
            .mapValues { (_, rows) -> rows.map { it.groupKey }.toSet() }
        return valid
            .groupBy { dayOf(it.timeMs, zone) }
            .mapValues { (day, daySamples) ->
                var monotonic = true
                val lastPerGroup = daySamples.groupBy { it.groupKey }.mapValues { (_, rows) ->
                    val ordered = rows.sortedBy { it.timeMs }
                    if (ordered.zipWithNext().any { (a, b) -> b.value < a.value }) monotonic = false
                    ordered.last().value
                }
                val closingMs = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val closingGroups = daySamples.filter { it.timeMs == closingMs }.map { it.groupKey }.toSet()
                val closed = lastPerGroup.keys.isNotEmpty() && lastPerGroup.keys.all { it in closingGroups }
                val startGroups = midnightGroups[day].orEmpty()
                val startClosed = lastPerGroup.keys.isNotEmpty() && lastPerGroup.keys.all { it in startGroups }
                DayTotal(day, lastPerGroup.values.sum(), lastPerGroup.size, monotonic, closed, startClosed)
            }
    }
}

package de.pulselibre

import android.content.Context
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

internal data class DashboardDaySeries(
    val points: List<DayObservation>,
    val count: Int,
    val minutesObserved: Int,
    val invalid: Int,
    val goal: Long?,
    val availableMinutes: Int,
    val duplicate: Int,
    val aggregateResolutionsMinutes: List<Int> = emptyList(),
    val aggregatePeriods: List<Pair<Instant, Instant>> = emptyList(),
    /** All accepted observations (not reduced for the chart); statistics use the complete identity set. */
    val observations: List<DayObservation> = points,
)

/** Projects stored rollups as aggregate points for the day dialog; it never invents individual sample times. */
internal object DashboardDayRollupProjection {
    fun project(metric: DashboardMeasurement, rows: List<ObservationRollups.Rollup>): DashboardDaySeries? {
        val selected = rows.filter { it.metric == metric.key }
        if (selected.isEmpty()) return null
        val projected = selected.mapNotNull { row ->
            val raw = if (LiveRollups.KINDS[metric.key] == LiveRollups.Kind.COUNTER) row.lastValue else row.mean
            val value = raw.takeIf { it.isFinite() }?.let { kotlin.math.round(it).toLong() } ?: return@mapNotNull null
            val time = if (LiveRollups.KINDS[metric.key] == LiveRollups.Kind.COUNTER) row.lastMs
                else row.startMs + (row.endMs - row.startMs) / 2
            DayObservation(
                time = Instant.ofEpochMilli(time),
                value = value,
                source = DashboardObservationSource.LIVE,
                identity = "live-rollup:${row.deviceId}:${row.metric}:${row.startMs}:${row.endMs}:$time:$value",
            ) to (Instant.ofEpochMilli(row.startMs) to Instant.ofEpochMilli(row.endMs))
        }
        val points = projected.map { it.first }
        if (points.isEmpty()) return null
        val represented = selected.sumOf { it.count }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val goal = if (metric == DashboardMeasurement.STEPS) rows.filter { it.metric == DashboardMeasurement.GOAL.key }
            .maxByOrNull { it.lastMs }?.lastValue?.takeIf { it.isFinite() && it > 0.0 }?.let { kotlin.math.round(it).toLong() }
        else null
        return DashboardDaySeries(points, represented, 0, 0, goal, 0, 0,
            selected.map { it.resolutionMinutes }.distinct().sorted(), projected.map { it.second })
    }
}

/** Streams the indexed day window; keeps original extrema and the latest point per observed minute. */
internal class DashboardDayReader(private val port: DashboardDayReadPort) {
    constructor(context: Context) : this(DatabaseDashboardDayReadPort(context))

    fun read(metric: DashboardMeasurement, day: DashboardDay, now: Instant): DashboardDaySeries {
        val buckets = linkedMapOf<Long, List<DayObservation>>()
        val allObservations = ArrayList<DayObservation>()
        val seenIdentities = HashSet<String>()
        var invalid = 0
        var count = 0
        var duplicate = 0
        var goal: Long? = null
        val compactedProjection = port.read(metric, day, now) {
            forEachEventPayload { payload ->
                val event = runCatching { JSONObject(payload) }.getOrNull()
                if (event == null || event.optInt("schema") != 1 ||
                    event.optString("type") != "reading" || event.optInt("service") != metric.service) return@forEachEventPayload
                val time = runCatching { Instant.parse(event.getString("received_at_utc")) }.getOrNull()
                val value = metric.value(event)
                if (time == null || !day.includes(time, now) || value == null) {
                    invalid++
                    return@forEachEventPayload
                }
                if (metric == DashboardMeasurement.STEPS) goal = DashboardMeasurement.GOAL.value(event)
                // Same line/payload identity is one stored record (SQLite line_sha256). Equal time or equal value
                // alone does not identify two different event lines.
                val identity = dashboardPayloadIdentity(payload)
                if (!seenIdentities.add(identity)) {
                    duplicate++
                    return@forEachEventPayload
                }
                count++
                val minute = Duration.between(day.start, time).toMinutes()
                val point = DayObservation(time, value, DashboardObservationSource.LIVE, identity)
                allObservations += point
                val candidates = buckets[minute].orEmpty() + point
                buckets[minute] = listOf(candidates.minBy { it.value }, candidates.maxBy { it.value }, point)
                    .distinct().sortedBy { it.time }
            }
            if (count == 0) rollupsIfCompacted()?.let { rows ->
                DashboardDayRollupProjection.project(metric, rows)
            } else null
        }
        compactedProjection?.let { return it }
        return DashboardDaySeries(
            buckets.values.flatten(), count, buckets.size, invalid, goal,
            day.availableMinutes(now), duplicate, observations = allObservations,
        )
    }
}

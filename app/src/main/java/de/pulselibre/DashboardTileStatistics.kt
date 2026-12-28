package de.pulselibre

import android.content.Context
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

internal enum class DashboardStatReason { MISSING, CUMULATIVE_COUNTER, NOT_ENOUGH_DAYS }

/** A statistic is either a finite value or an explicit unavailable state; missing data is never turned into 0. */
internal data class DashboardStatValue(val value: Double? = null, val reason: DashboardStatReason? = null) {
    val available: Boolean get() = value != null && value.isFinite()
    companion object {
        fun of(value: Double?): DashboardStatValue =
            if (value != null && value.isFinite()) DashboardStatValue(value) else missing()
        fun missing(): DashboardStatValue = DashboardStatValue(reason = DashboardStatReason.MISSING)
        fun unavailable(reason: DashboardStatReason): DashboardStatValue = DashboardStatValue(reason = reason)
    }
}

internal data class DashboardPeriodStats(
    val min: DashboardStatValue,
    val average: DashboardStatValue,
    val max: DashboardStatValue,
    val validDays: Int,
    val windowDays: Int,
) {
    val coverageFraction: Double? get() = if (windowDays > 0) validDays.toDouble() / windowDays else null
}

internal enum class DashboardTrend { UP, DOWN, STABLE }

internal data class DashboardPeriodComparison(
    val currentAverage: DashboardStatValue,
    val previousAverage: DashboardStatValue,
    val delta: DashboardStatValue,
    val trend: DashboardTrend?,
)

internal data class DashboardTileStatistics(
    val tileId: String,
    val kind: DashboardTileKind,
    val current: Double? = null,
    val todayMin: DashboardStatValue = DashboardStatValue.missing(),
    val todayAverage: DashboardStatValue = DashboardStatValue.missing(),
    val todayMax: DashboardStatValue = DashboardStatValue.missing(),
    val hourly: List<Double?> = List(24) { null },
    val todayCount: Int = 0,
    val minutesObserved: Int = 0,
    val availableMinutes: Int = 0,
    val week: DashboardPeriodStats = DashboardStatisticsCalculator.emptyPeriod(7),
    val month: DashboardPeriodStats = DashboardStatisticsCalculator.emptyPeriod(30),
    val previousPeriod: DashboardPeriodComparison = DashboardStatisticsCalculator.emptyComparison(),
    val weekSameTimeAverage: Double? = null,
    val weekSameTimeDelta: Double? = null,
    val weekSameTimeDays: Int = 0,
    val lastUpdated: Instant? = null,
    val sourcesNote: String? = null,
    val goal: Long? = null,
    val goalProgress: Double? = null,
    val goalReached: Boolean? = null,
    val fit: FitDaySummary? = null,
    val bandDay: MonitoringDailyTotals.DayTotal? = null,
    val bandDayLatestMs: Long? = null,
    val spo2Bands: Triple<Double, Double, Double>? = null,
) {
    val coveragePercent: Double?
        get() = if (availableMinutes > 0) 100.0 * minutesObserved.coerceIn(0, availableMinutes) / availableMinutes else null
}

/** Pure aggregation contract shared by all numeric overview tiles (#1418). */
internal object DashboardStatisticsCalculator {
    private const val TREND_EPSILON = 0.05

    fun emptyPeriod(windowDays: Int): DashboardPeriodStats = DashboardPeriodStats(
        DashboardStatValue.missing(), DashboardStatValue.missing(), DashboardStatValue.missing(), 0, windowDays
    )

    fun emptyComparison(): DashboardPeriodComparison = DashboardPeriodComparison(
        DashboardStatValue.missing(), DashboardStatValue.missing(), DashboardStatValue.missing(), null
    )

    fun period(dailyValues: Map<LocalDate, Double>, today: LocalDate, days: Int): DashboardPeriodStats {
        val values = (1..days).mapNotNull { offset ->
            dailyValues[today.minusDays(offset.toLong())]?.takeIf { it.isFinite() }
        }
        return if (values.isEmpty()) emptyPeriod(days) else DashboardPeriodStats(
            min = DashboardStatValue.of(values.min()),
            average = DashboardStatValue.of(values.average()),
            max = DashboardStatValue.of(values.max()),
            validDays = values.size,
            windowDays = days,
        )
    }

    fun comparison(dailyValues: Map<LocalDate, Double>, today: LocalDate, days: Int): DashboardPeriodComparison {
        val current = period(dailyValues, today, days).average
        val previousValues = ((days + 1)..(days * 2)).mapNotNull { offset ->
            dailyValues[today.minusDays(offset.toLong())]?.takeIf { it.isFinite() }
        }
        val previous = DashboardStatValue.of(previousValues.takeIf { it.isNotEmpty() }?.average())
        if (!current.available || !previous.available) {
            return DashboardPeriodComparison(current, previous, DashboardStatValue.missing(), null)
        }
        val delta = current.value!! - previous.value!!
        return DashboardPeriodComparison(
            current, previous, DashboardStatValue.of(delta),
            when {
                delta > TREND_EPSILON -> DashboardTrend.UP
                delta < -TREND_EPSILON -> DashboardTrend.DOWN
                else -> DashboardTrend.STABLE
            },
        )
    }

    fun summarize(
        descriptor: DashboardTileDescriptor,
        insight: TileInsight,
        dailyValues: Map<LocalDate, Double> = emptyMap(),
        today: LocalDate,
        goal: Long? = null,
        goalProgress: Double? = null,
        goalReached: Boolean? = null,
        lastUpdated: Instant? = null,
        sourcesNote: String? = null,
    ): DashboardTileStatistics {
        val cumulative = descriptor.kind == DashboardTileKind.CUMULATIVE
        val gauge = descriptor.kind == DashboardTileKind.GAUGE
        val min = when {
            cumulative -> DashboardStatValue.unavailable(DashboardStatReason.CUMULATIVE_COUNTER)
            !gauge -> DashboardStatValue.missing()
            else -> DashboardStatValue.of(insight.min)
        }
        val avg = when {
            cumulative -> DashboardStatValue.unavailable(DashboardStatReason.CUMULATIVE_COUNTER)
            !gauge -> DashboardStatValue.missing()
            else -> DashboardStatValue.of(insight.average)
        }
        val max = when {
            cumulative -> DashboardStatValue.unavailable(DashboardStatReason.CUMULATIVE_COUNTER)
            !gauge -> DashboardStatValue.missing()
            else -> DashboardStatValue.of(insight.max)
        }
        return DashboardTileStatistics(
            tileId = descriptor.id,
            kind = descriptor.kind,
            current = insight.current?.takeIf { it.isFinite() },
            todayMin = min,
            todayAverage = avg,
            todayMax = max,
            hourly = insight.hourly,
            todayCount = insight.count,
            minutesObserved = insight.minutesObserved,
            availableMinutes = insight.availableMinutes,
            week = period(dailyValues, today, 7),
            month = period(dailyValues, today, 30),
            previousPeriod = comparison(dailyValues, today, 7),
            weekSameTimeAverage = insight.weekAtThisTime,
            weekSameTimeDelta = insight.deltaToWeek,
            weekSameTimeDays = insight.weekDays,
            lastUpdated = lastUpdated,
            sourcesNote = sourcesNote,
            goal = goal,
            goalProgress = goalProgress,
            goalReached = goalReached,
            fit = insight.fit,
            bandDay = insight.bandDay,
            bandDayLatestMs = insight.bandDayLatestMs,
            spo2Bands = insight.bands,
        )
    }
}

/** Pure transformation from raw local observations to one daily value per local calendar day. */
internal object DashboardDailyValues {
    fun summarize(
        points: List<Pair<Instant, Double>>,
        metric: DashboardMeasurement,
        zone: ZoneId,
        startDate: LocalDate,
        endDateExclusive: LocalDate,
    ): Map<LocalDate, Double> {
        val valid = points.mapNotNull { (at, value) ->
            if (!value.isFinite()) return@mapNotNull null
            val day = at.atZone(zone).toLocalDate()
            if (day.isBefore(startDate) || !day.isBefore(endDateExclusive)) return@mapNotNull null
            Triple(day, at, value)
        }.distinctBy { it.second to it.third }
        if (valid.isEmpty()) return emptyMap()
        val cumulative = metric in TileInsightCalc.CUMULATIVE
        return valid.groupBy { it.first }.mapNotNull { (day, rows) ->
            val byTime = rows.groupBy { it.second }.mapValues { (_, same) -> same.map { it.third }.distinct() }
            if (byTime.values.any { it.size > 1 }) return@mapNotNull null
            val ordered = byTime.entries.sortedBy { it.key }.map { it.value.single() }
            if (ordered.isEmpty()) return@mapNotNull null
            if (cumulative) {
                if (ordered.zipWithNext().any { (a, b) -> b + 1e-9 < a }) return@mapNotNull null
                day to ordered.last()
            } else {
                day to ordered.average()
            }
        }.toMap()
    }
}

/** One bounded read per metric over the complete-day window; reuses the existing daily-value port and FIT history. */
internal class DashboardPeriodReader(
    private val context: Context,
    private val dailyValueReadPort: DailyValueReadPort = DatabaseDailyValueReadPort(context),
    private val fitReaderFactory: (Context) -> FitHistoryReader = { FitHistoryReader(it) },
) {
    fun read(
        metric: DashboardMeasurement,
        zone: ZoneId,
        today: LocalDate,
        days: Int = 60,
        now: Instant = Instant.now(),
    ): Map<LocalDate, Double> {
        val startDate = today.minusDays(days.toLong())
        val start = startDate.atStartOfDay(zone).toInstant()
        val end = minOf(today.atStartOfDay(zone).toInstant(), now)
        if (!start.isBefore(end)) return emptyMap()
        val points = ArrayList<Pair<Instant, Double>>()
        try {
            points += dailyValueReadPort.read(metric, start, end)
        } catch (_: Exception) { /* An unavailable reader stays empty, never invents days. */ }
        val series = BandSeries.of(metric)
        if (series != null) {
            try {
                fitReaderFactory(context).read(series, start, end).points.forEach { point ->
                    points += point.receivedAt to point.value.toDouble()
                }
            } catch (_: Exception) { /* Band history is optional; keep valid live rows if it fails. */ }
        }
        return DashboardDailyValues.summarize(points, metric, zone, startDate, today)
    }
}

internal object DashboardStatFormat {
    fun value(context: Context, value: Double, unit: String): String {
        val locale = context.displayLocale()
        val number = java.text.NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = 0
            maximumFractionDigits = if (abs(value) >= 100.0 || value == Math.rint(value)) 0 else 1
        }.format(value)
        val cleanUnit = when {
            unit.startsWith("Geräteskala") -> ""
            unit == "Schritte" -> context.getString(R.string.dash_unit_steps)
            else -> unit
        }
        return if (cleanUnit.isBlank()) number else "$number $cleanUnit"
    }
}

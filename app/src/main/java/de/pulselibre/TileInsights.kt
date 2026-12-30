package de.pulselibre

import android.content.Context
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** What a tile shows beyond its current value: today's range, a 24-hour sparkline and the 7-day same-time average. */
internal data class TileInsight(
    val metric: DashboardMeasurement,
    val cumulative: Boolean,
    val count: Int,
    val current: Double?,
    val min: Double?,
    val max: Double?,
    val average: Double?,
    /** 24 hourly values of the local day (hourly mean, or last counter value for cumulative metrics); null = no data. */
    val hourly: List<Double?>,
    /** Mean (or counter value) at this time of day over the previous days that have data. */
    val weekAtThisTime: Double?,
    val weekDays: Int,
    /** SpO₂ only: share of today's readings in the orientation bands (≥95, 90–94, <90), percent; else null. */
    val bands: Triple<Double, Double, Double>?,
    /** Heart rate only: today's values from band FIT files (band MEASUREMENT time); kept apart from the live values above (#334). */
    val fit: FitDaySummary? = null,
    /** Active calories only: band daily total (#329), shown only when every counter rose monotonically that day. */
    val bandDay: MonitoringDailyTotals.DayTotal? = null,
    val bandDayLatestMs: Long? = null,
    /** Data coverage of the local day window (observed minute buckets / available minute buckets up to now). */
    val minutesObserved: Int = 0,
    val availableMinutes: Int = 0,
    /**
     * Display average following the canonical metric rules: time-weighted observed mean for gauges, median for
     * resting pulse, last counter value for cumulative counters. [average] stays the legacy arithmetic mean for
     * callers/tests that explicitly compare the old field; new #1418 statistics use this value.
     */
    val summaryAverage: Double? = average,
) {
    val deltaToWeek: Double? get() = if (current != null && weekAtThisTime != null) current - weekAtThisTime else null
}

/** Today's band-measured (FIT) values of one metric; never combined with live reception-time values. */
/** Fewer band values than this on today's date: show the newest earlier band day instead (labelled with its date). */
internal const val MIN_FIT_DAY_VALUES = 12

internal data class FitDaySummary(val date: LocalDate, val count: Int, val min: Double, val max: Double, val average: Double, val hourly: List<Double?>)

internal object TileInsightCalc {
    /** Null when the band delivered nothing for [day] (up to [now]); hourly means use the band's measurement time. */
    fun summarizeFit(points: List<HistoryPoint>, day: DashboardDay, now: Instant): FitDaySummary? {
        val valid = points.filter { day.includes(it.receivedAt, now) }
        if (valid.isEmpty()) return null
        val hourly = arrayOfNulls<Double>(24)
        valid.groupBy { it.receivedAt.atZone(day.zone).hour }.forEach { (h, list) -> hourly[h] = list.map { it.value.toDouble() }.average() }
        val values = valid.map { it.value.toDouble() }
        return FitDaySummary(day.date, values.size, values.min(), values.max(), values.average(), hourly.toList())
    }

    /**
     * Live and band observations of one measure as one time-ordered series (#763). With source/record identity,
     * only identical stable identities collapse; legacy anonymous fixtures keep their historical exact-pair behavior.
     */
    fun merge(live: List<DayObservation>, band: List<DayObservation>): List<DayObservation> {
        if (band.isEmpty()) return live
        val anonymousLegacy = live.all { it.identity == null && it.source == null } &&
            band.all { it.identity == null && it.source == null }
        if (anonymousLegacy) return (live + band).distinctBy { it.time to it.value }.sortedBy { it.time }
        val liveObs = live.map {
            DashboardObservation(it.source ?: DashboardObservationSource.LIVE, it.time, it.value.toDouble(), it.identity)
        }
        val bandObs = band.map {
            DashboardObservation(it.source ?: DashboardObservationSource.FIT, it.time, it.value.toDouble(), it.identity)
        }
        return DashboardPeriodReader.mergeLiveAndFitObservations(liveObs, bandObs).map { it.toDayObservation() }
    }

    val CUMULATIVE = setOf(DashboardMeasurement.STEPS, DashboardMeasurement.CALORIES_TOTAL,
        DashboardMeasurement.CALORIES_ACTIVE, DashboardMeasurement.MODERATE, DashboardMeasurement.VIGOROUS)

    /** Minimum number of past days with data before a same-time average is shown. */
    const val MIN_WEEK_DAYS = 3

    fun summarize(metric: DashboardMeasurement, points: List<DayObservation>, day: DashboardDay, now: Instant,
                  weekValues: List<Double>, minutesObserved: Int = 0, availableMinutes: Int = 0): TileInsight {
        val cumulative = metric in CUMULATIVE
        val valid = points.filter { day.includes(it.time, now) }.sortedBy { it.time }
        val values = valid.map { it.value.toDouble() }
        val hourly = arrayOfNulls<Double>(24)
        val zone = day.zone
        val byHour = valid.groupBy { it.time.atZone(zone).hour }
        for ((h, list) in byHour) hourly[h] = if (cumulative) list.maxOf { it.value }.toDouble() else list.map { it.value.toDouble() }.average()
        val bands = if (metric == DashboardMeasurement.OXYGEN && values.isNotEmpty()) {
            val n = values.size.toDouble()
            Triple(100.0 * values.count { it >= 95 } / n, 100.0 * values.count { it in 90.0..94.999 } / n, 100.0 * values.count { it < 90 } / n)
        } else null
        val week = if (weekValues.size >= MIN_WEEK_DAYS) weekValues.average() else null
        val summary = when {
            values.isEmpty() -> null
            cumulative -> values.last()
            else -> DailyAggregation.aggregate(metric, values)
        }
        return TileInsight(metric, cumulative, values.size, values.lastOrNull(), values.minOrNull(), values.maxOrNull(),
            if (values.isEmpty()) null else if (cumulative) values.last() else values.average(),
            hourly.toList(), week, weekValues.size, bands,
            minutesObserved = minutesObserved, availableMinutes = availableMinutes, summaryAverage = summary)
    }

    /** Whole local days before [today] (1..[days]) with the time-of-day window around [now]. */
    fun pastWindows(now: Instant, zone: ZoneId, days: Int = 7, halfWidth: Duration = Duration.ofMinutes(30)): List<Pair<Instant, Instant>> {
        val local = now.atZone(zone)
        return (1..days).map { d ->
            val center = local.minusDays(d.toLong()).toInstant()
            center.minus(halfWidth) to center.plus(halfWidth)
        }
    }

    fun format(value: Double, unit: String): String {
        val text = if (value >= 100 || value == Math.rint(value)) String.format(java.util.Locale.GERMANY, "%,.0f", value)
            else String.format(java.util.Locale.GERMANY, "%.1f", value)
        return if (unit.isBlank()) text else "$text $unit"
    }
}

internal class TileInsightReader(
    private val context: Context,
    private val weekTimeReadPort: TileWeekTimeReadPort = DatabaseTileWeekTimeReadPort(context),
    private val activeCaloriesReadPort: TileActiveCaloriesReadPort = DatabaseTileActiveCaloriesReadPort(context),
    private val dayReader: DashboardDayReader = DashboardDayReader(context),
    private val fitReaderFactory: (Context) -> FitHistoryReader = { FitHistoryReader(it) },
    private val selectionProvider: (Context) -> CanonicalDeviceSelection = { MeasurementDeviceSelectionStore.read(it) },
) {
    fun read(
        metric: DashboardMeasurement,
        zone: ZoneId,
        now: Instant,
        weekValuesOverride: List<Double>? = null,
    ): TileInsight {
        val day = DashboardDay(LocalDate.ofEpochDay(now.atZone(zone).toLocalDate().toEpochDay()), zone)
        val selection = selectionProvider(context)
        if (selection is CanonicalDeviceSelection.Device) {
            return readCanonical(metric, day, zone, now, selection.deviceId, weekValuesOverride)
        }
        val todaySeries = dayReader.read(metric, day, now)
        val today = todaySeries.observations
        val cumulative = metric in TileInsightCalc.CUMULATIVE
        val weekValues = weekValuesOverride ?: weekTimeReadPort.read(
            TileWeekTimeReadRequest(metric, cumulative, TileInsightCalc.pastWindows(now, zone))
        )
        // #1050: every measure with a band (FIT) series gets its band history, not only heart rate.
        val series = BandSeries.of(metric)
        val fit = if (series == null) null else try {
            val reader = fitReaderFactory(context)
            // Band history is usually older than today: show today's band values, else the newest day that has some (labelled with its date).
            fun summaryFor(fitDay: DashboardDay): FitDaySummary? {
                val window = reader.read(series, fitDay.start, maxOf(fitDay.start.plusSeconds(1), minOf(fitDay.end, now.plusSeconds(60))))
                return TileInsightCalc.summarizeFit(window.points, fitDay, now)
            }
            val latest = reader.latestMeasuredAt(series, now)
            if (latest == null) null else {
                val first = summaryFor(if (latest >= day.start) day else DashboardDay(latest.atZone(zone).toLocalDate(), zone))
                // A band day with only a few values (e.g. a single reading just after midnight) says little: prefer the newest richer day.
                if (first != null && first.date == day.date && first.count < MIN_FIT_DAY_VALUES) {
                    val earlier = reader.latestMeasuredAt(series, day.start.minusMillis(1))
                    val older = earlier?.let { summaryFor(DashboardDay(it.atZone(zone).toLocalDate(), zone)) }
                    if (older != null && older.count > first.count) older else first
                } else first
            }
        } catch (_: Exception) { null }
        // #763: one series per measure. Today's band values join the live values in the same summary and sparkline;
        // only an older band day (no band values today) stays a separate, dated text line.
        val todaysBand = if (series != null && fit != null && fit.date == day.date) try {
            fitReaderFactory(context).dashboardObservations(
                series, day.start, maxOf(day.start.plusSeconds(1), minOf(day.end, now.plusSeconds(60))),
            )
        } catch (_: Exception) { emptyList() } else emptyList()
        var bandDay: MonitoringDailyTotals.DayTotal? = null
        var bandLatest: Long? = null
        if (metric == DashboardMeasurement.CALORIES_ACTIVE) {
            val active = readTileActiveCaloriesOrEmpty(
                activeCaloriesReadPort,
                TileActiveCaloriesReadRequest(day.start.toEpochMilli(), now.toEpochMilli(), day.date, zone)
            )
            bandDay = active.dayTotal
            bandLatest = active.latestMs
        }
        // B6/N14: today and complete historical days share the record-identity merge contract. Only identical stable
        // source identities collapse; equal instant/value across different records/sources never does.
        val liveObservations = today.map {
            DashboardObservation(
                source = it.source ?: DashboardObservationSource.LIVE,
                time = it.time,
                value = it.value.toDouble(),
                identity = it.identity,
            )
        }
        val merged = DashboardPeriodReader.mergeLiveAndFitObservations(liveObservations, todaysBand)
            .map { it.toDayObservation() }
        return TileInsightCalc.summarize(
            metric, merged, day, now, weekValues,
            minutesObserved = todaySeries.minutesObserved, availableMinutes = todaySeries.availableMinutes,
        ).copy(fit = fit?.takeIf { todaysBand.isEmpty() }, bandDay = bandDay, bandDayLatestMs = bandLatest)
    }

    /**
     * B3/B6: explicit canonical device selection uses only that device's admitted canonical observations for the
     * current value, today statistics, week-at-this-time and period reads. R1 events and unfiltered FIT tables are
     * never mixed into this path.
     */
    private fun readCanonical(
        metric: DashboardMeasurement,
        day: DashboardDay,
        zone: ZoneId,
        now: Instant,
        deviceId: String,
        weekValuesOverride: List<Double>?,
    ): TileInsight {
        val end = minOf(day.end, now.plusSeconds(60))
        val todayReadings = DashboardPeriodReader.readCanonicalObservations(
            context, deviceId, metric, day.start, end,
        )
        val today = DashboardPeriodReader.mergeLiveAndFitObservations(
            todayReadings.filter { day.includes(it.time, now) }, emptyList(),
        ).map { it.toDayObservation() }
        val weekValues = weekValuesOverride ?: run {
            val windows = TileInsightCalc.pastWindows(now, zone)
            if (windows.isEmpty()) emptyList()
            else {
                val start = windows.minOf { it.first }
                val finish = windows.maxOf { it.second }
                val past = DashboardPeriodReader.readCanonicalObservations(context, deviceId, metric, start, finish)
                weekValuesFor(metric, past.map { it.time to it.value }, windows)
            }
        }
        val minutes = todayReadings.filter { day.includes(it.time, now) }
            .map { Duration.between(day.start, it.time).toMinutes() }.distinct().size
        return TileInsightCalc.summarize(
            metric, today, day, now, weekValues,
            minutesObserved = minutes, availableMinutes = day.availableMinutes(now),
        )
    }

    companion object {
        /** Week-at-this-time rule shared by the default window query and precomputed period points. */
        internal fun weekValuesFor(
            metric: DashboardMeasurement,
            points: List<Pair<Instant, Double>>,
            windows: List<Pair<Instant, Instant>>,
        ): List<Double> {
            val cumulative = metric in TileInsightCalc.CUMULATIVE
            return windows.mapNotNull { (from, to) ->
                val inWindow = points.filter { it.first >= from && it.first <= to }.sortedBy { it.first }
                if (inWindow.isEmpty()) null
                else if (cumulative) inWindow.last().second
                else inWindow.map { it.second }.average()
            }
        }
    }
}

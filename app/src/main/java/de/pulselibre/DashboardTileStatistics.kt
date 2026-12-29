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
    /**
     * B7: days among [validDays] whose daily value rests on exactly one accepted measurement. They count as days with
     * data, never as full-day coverage; the UI reports them separately so a period is not implied to be dense.
     */
    val singleSampleDays: Int = 0,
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

    /**
     * Aggregates complete days [today-days, today). [validDays] counts days with a finite value (at least one
     * measurement); [sampleCounts] optionally names how many accepted measurements each day contributed so
     * single-measurement days are reported separately (B7) instead of being implied as complete days.
     */
    fun period(
        dailyValues: Map<LocalDate, Double>,
        today: LocalDate,
        days: Int,
        sampleCounts: Map<LocalDate, Int> = emptyMap(),
    ): DashboardPeriodStats {
        val entries = (1..days).mapNotNull { offset ->
            val date = today.minusDays(offset.toLong())
            dailyValues[date]?.takeIf { it.isFinite() }?.let { date to it }
        }
        val values = entries.map { it.second }
        return if (values.isEmpty()) emptyPeriod(days) else DashboardPeriodStats(
            min = DashboardStatValue.of(values.min()),
            average = DashboardStatValue.of(values.average()),
            max = DashboardStatValue.of(values.max()),
            validDays = values.size,
            windowDays = days,
            singleSampleDays = entries.count { (date, _) -> sampleCounts[date] == 1 },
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
        dailySampleCounts: Map<LocalDate, Int> = emptyMap(),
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
            else -> DashboardStatValue.of(insight.summaryAverage)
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
            week = period(dailyValues, today, 7, dailySampleCounts),
            month = period(dailyValues, today, 30, dailySampleCounts),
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

/**
 * Pure transformation from raw local observations to one daily value per local calendar day (#1418).
 *
 * Rules (no parallel definition; shared with [DailyAggregation]):
 * - finite values only, exact `(instant, value)` repeats count once;
 * - conflicting values at the exact same instant reject only that local day instead of inventing a value;
 * - resting pulse uses the day median, cumulative counters use the day maximum (counter reset semantics of the
 *   existing step rule), other gauges use the arithmetic sample mean of the day's accepted observations;
 * - means are explicitly sample means (not time-weighted): spot readings do not define how long a value persisted,
 *   and regular device cadences have no hidden weighting; period averages weight each local day equally. Data
 *   coverage (observed minutes today, days-with-data and single-measurement days in a period) is reported
 *   separately in the UI (B7: a single-measurement day is not presented as a complete day).
 */
internal data class DashboardDailySummary(
    val values: Map<LocalDate, Double>,
    /** Number of accepted measurements behind each day's value; 1 marks a single-measurement day (B7). */
    val sampleCounts: Map<LocalDate, Int>,
)

internal object DashboardDailyValues {
    fun summarize(
        points: List<Pair<Instant, Double>>,
        metric: DashboardMeasurement,
        zone: ZoneId,
        startDate: LocalDate,
        endDateExclusive: LocalDate,
    ): Map<LocalDate, Double> = summarizeDetailed(points, metric, zone, startDate, endDateExclusive).values

    fun summarizeDetailed(
        points: List<Pair<Instant, Double>>,
        metric: DashboardMeasurement,
        zone: ZoneId,
        startDate: LocalDate,
        endDateExclusive: LocalDate,
    ): DashboardDailySummary {
        val valid = points.mapNotNull { (at, value) ->
            if (!value.isFinite()) return@mapNotNull null
            val day = at.atZone(zone).toLocalDate()
            if (day.isBefore(startDate) || !day.isBefore(endDateExclusive)) return@mapNotNull null
            Triple(day, at, value)
        }.distinctBy { it.second to it.third }
        if (valid.isEmpty()) return DashboardDailySummary(emptyMap(), emptyMap())
        val values = LinkedHashMap<LocalDate, Double>()
        val counts = LinkedHashMap<LocalDate, Int>()
        for ((day, rows) in valid.groupBy { it.first }) {
            val byTime = rows.groupBy { it.second }.mapValues { (_, same) -> same.map { it.third }.distinct() }
            if (byTime.values.any { it.size > 1 }) continue
            val ordered = byTime.entries.sortedBy { it.key }.map { it.value.single() }
            if (ordered.isEmpty()) continue
            values[day] = DailyAggregation.aggregate(metric, ordered)
            counts[day] = ordered.size
        }
        return DashboardDailySummary(values, counts)
    }
}

/** One exact, covered day-tier rollup used only when the compacted day has no raw rows left (N1). */
internal data class DashboardRollupDay(
    val deviceId: String,
    val metric: String,
    val unit: String,
    val startMs: Long,
    val endMs: Long,
    val count: Long,
    val sum: Double,
    val min: Double,
    val max: Double,
    val lastMs: Long,
    val lastValue: Double,
    /** True for the FIT band rollup, false for the live CIRQA rollup. */
    val fit: Boolean,
)

/** Reads verified complete-local-day rollups; only covered, exactly day-aligned and validated buckets are returned. */
internal fun interface DashboardRollupReadPort {
    fun read(
        metric: DashboardMeasurement,
        zone: ZoneId,
        startInclusive: Instant,
        endExclusive: Instant,
    ): List<DashboardRollupDay>
}

internal class DatabaseDashboardRollupReadPort(private val context: Context) : DashboardRollupReadPort {
    override fun read(
        metric: DashboardMeasurement,
        zone: ZoneId,
        startInclusive: Instant,
        endExclusive: Instant,
    ): List<DashboardRollupDay> = try {
        CirqaDatabase(context).use { readFrom(it.readableDatabase, metric, zone, startInclusive, endExclusive) }
    } catch (_: Exception) { emptyList() }

    companion object {
        /** Shared read path for the standalone reader and the single-session batch port. */
        internal fun readFrom(
            db: android.database.sqlite.SQLiteDatabase,
            metric: DashboardMeasurement,
            zone: ZoneId,
            startInclusive: Instant,
            endExclusive: Instant,
        ): List<DashboardRollupDay> {
            val out = ArrayList<DashboardRollupDay>()
            val startMs = startInclusive.toEpochMilli()
            val endMs = endExclusive.toEpochMilli()
            if (endMs <= startMs) return out
            val startDate = startInclusive.atZone(zone).toLocalDate()
            val endDate = endExclusive.atZone(zone).toLocalDate()
            fun completeLocalDay(start: Long, end: Long): LocalDate? {
                val day = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
                if (day.isBefore(startDate) || !day.isBefore(endDate)) return null
                return day.takeIf {
                    it.atStartOfDay(zone).toInstant().toEpochMilli() == start &&
                        it.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() == end
                }
            }
            fun valid(count: Long, sum: Double, min: Double, max: Double, lastValue: Double): Boolean =
                count > 0 && listOf(sum, min, max, lastValue).all { it.isFinite() } && max >= min

            val series = BandSeries.of(metric)
            if (series != null && db.hasUserTable(ObservationRollups.TABLE)) {
                try {
                    val cutoff = ObservationRollups.rawCutoff(db)
                    val hasLedger = FitRetentionLedger.hasEntries(db)
                    db.rawQuery(
                        """SELECT device_id,metric,unit,bucket_start_ms,bucket_end_ms,value_count,value_sum,
                                  value_min,value_max,last_ms,last_value
                           FROM ${ObservationRollups.TABLE}
                           WHERE metric=? AND unit=? AND tier_hours=24 AND bucket_start_ms>=? AND bucket_start_ms<?""",
                        arrayOf(series.metric, series.unit, startMs.toString(), endMs.toString()),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val device = c.getString(0)
                            val metricKey = c.getString(1)
                            val unit = c.getString(2)
                            val start = c.getLong(3)
                            val end = c.getLong(4)
                            val count = c.getLong(5)
                            val sum = c.getDouble(6)
                            val min = c.getDouble(7)
                            val max = c.getDouble(8)
                            val lastMs = c.getLong(9)
                            val lastValue = c.getDouble(10)
                            if (completeLocalDay(start, end) == null) continue
                            if (!valid(count, sum, min, max, lastValue) || lastMs !in start until end) continue
                            val covered = end <= cutoff ||
                                (hasLedger && try {
                                    FitRetentionLedger.covered(db, device, metricKey, unit, start, end)
                                } catch (_: Exception) { false })
                            if (!covered) continue
                            val rollup = ObservationRollups.Rollup(
                                device, metricKey, unit, 24, start, end, count, sum, min, max,
                                start, lastMs, lastValue,
                            )
                            if (try { ObservationRollups.hasRawValues(db, rollup) } catch (_: Exception) { true }) continue
                            out += DashboardRollupDay(device, metricKey, unit, start, end, count, sum, min, max,
                                lastMs, lastValue, fit = true)
                        }
                    }
                } catch (_: Exception) { /* Missing/partial rollup tables yield no aggregate, never invented data. */ }
            }

            val liveUnit = LiveReadingFields.FIELDS.values.asSequence().flatten()
                .firstOrNull { it.first == metric.key }?.second
            if (liveUnit != null && metric.key in LiveRollups.KINDS && db.hasUserTable(LiveRollups.TABLE)) {
                try {
                    val cutoff = LiveRollups.liveCutoff(db)
                    if (cutoff > 0) {
                        db.rawQuery(
                            """SELECT device_id,metric,unit,bucket_start_ms,bucket_end_ms,value_count,value_sum,
                                      value_min,value_max,last_ms,last_value
                               FROM ${LiveRollups.TABLE}
                               WHERE metric=? AND unit=? AND tier_hours=24 AND bucket_start_ms>=? AND bucket_start_ms<?""",
                            arrayOf(metric.key, liveUnit, startMs.toString(), endMs.toString()),
                        ).use { c ->
                            while (c.moveToNext()) {
                                val device = c.getString(0)
                                val metricKey = c.getString(1)
                                val unit = c.getString(2)
                                val start = c.getLong(3)
                                val end = c.getLong(4)
                                val count = c.getLong(5)
                                val sum = c.getDouble(6)
                                val min = c.getDouble(7)
                                val max = c.getDouble(8)
                                val lastMs = c.getLong(9)
                                val lastValue = c.getDouble(10)
                                if (completeLocalDay(start, end) == null) continue
                                if (!valid(count, sum, min, max, lastValue) || lastMs !in start until end) continue
                                if (end > cutoff) continue
                                out += DashboardRollupDay(device, metricKey, unit, start, end, count, sum, min, max,
                                    lastMs, lastValue, fit = false)
                            }
                        }
                    }
                } catch (_: Exception) { /* Missing/partial rollup tables yield no aggregate, never invented data. */ }
            }
            return out
        }
    }
}

/** Session-bound rollup reader used by the one-session overview batch (B11). */
internal class SessionDashboardRollupReadPort(private val db: android.database.sqlite.SQLiteDatabase) : DashboardRollupReadPort {
    override fun read(
        metric: DashboardMeasurement,
        zone: ZoneId,
        startInclusive: Instant,
        endExclusive: Instant,
    ): List<DashboardRollupDay> = try {
        DatabaseDashboardRollupReadPort.readFrom(db, metric, zone, startInclusive, endExclusive)
    } catch (_: Exception) { emptyList() }
}

/**
 * One bounded read per metric over the complete-day window; reuses the existing daily-value port and FIT history.
 * For an explicitly selected canonical device only that device's admitted canonical observations are read (never R1
 * events or another device's FIT series). On the default CIRQA path live (reception time) and FIT (measurement time)
 * rows are combined through [mergeLiveAndFit] using the shared identity/time contract; compacted older days fall
 * back to exact, covered day-tier rollups (N1) without ever mixing raw and aggregate rows for the same day.
 */
internal class DashboardPeriodReader(
    private val context: Context,
    private val dailyValueReadPort: DailyValueReadPort = DatabaseDailyValueReadPort(context),
    private val selectionProvider: (Context) -> CanonicalDeviceSelection = { MeasurementDeviceSelectionStore.read(it) },
    private val rollupReadPort: DashboardRollupReadPort = DatabaseDashboardRollupReadPort(context),
    private val fitReaderFactory: (Context) -> FitHistoryReader = { FitHistoryReader(it) },
) {
    internal data class PeriodSeries(
        val rawPoints: List<Pair<Instant, Double>>,
        val values: Map<LocalDate, Double>,
        val sampleCounts: Map<LocalDate, Int>,
        val rawDays: Set<LocalDate>,
        val rollupDays: Set<LocalDate>,
    )

    fun read(
        metric: DashboardMeasurement,
        zone: ZoneId,
        today: LocalDate,
        days: Int = 60,
        now: Instant = Instant.now(),
    ): Map<LocalDate, Double> = readSeries(metric, zone, today, days, now).values

    /** Raw plus covered rollup-derived daily values for the complete-day window (N1/B7). */
    internal fun readSeries(
        metric: DashboardMeasurement,
        zone: ZoneId,
        today: LocalDate,
        days: Int = 60,
        now: Instant = Instant.now(),
    ): PeriodSeries {
        val startDate = today.minusDays(days.toLong())
        val start = startDate.atStartOfDay(zone).toInstant()
        val end = minOf(today.atStartOfDay(zone).toInstant(), now)
        val selection = selectionProvider(context)
        val canonical = selection is CanonicalDeviceSelection.Device
        var liveRaw: List<Pair<Instant, Double>> = emptyList()
        var fitRaw: List<Pair<Instant, Double>> = emptyList()
        val rawPoints = if (!start.isBefore(end)) emptyList() else if (canonical) {
            readCanonicalObservations(context, selection.deviceId, metric, start, end)
        } else {
            val live = ArrayList<Pair<Instant, Double>>()
            try {
                live += dailyValueReadPort.read(metric, start, end)
            } catch (_: Exception) { /* An unavailable reader stays empty, never invents days. */ }
            val fit = ArrayList<Pair<Instant, Double>>()
            val series = BandSeries.of(metric)
            if (series != null) {
                try {
                    fitReaderFactory(context).read(series, start, end).points.forEach { point ->
                        fit += point.receivedAt to point.value.toDouble()
                    }
                } catch (_: Exception) { /* Band history is optional; keep valid live rows if it fails. */ }
            }
            liveRaw = live
            fitRaw = fit
            mergeLiveAndFit(metric, zone, live, fit)
        }
        val summary = DashboardDailyValues.summarizeDetailed(rawPoints, metric, zone, startDate, today)
        val rawPresentDays = rawPoints.asSequence().mapNotNull { (at, value) ->
            if (!value.isFinite()) null else at.atZone(zone).toLocalDate()
                .takeIf { !it.isBefore(startDate) && it.isBefore(today) }
        }.toSet()
        val values = LinkedHashMap(summary.values)
        val counts = LinkedHashMap(summary.sampleCounts)
        val rollupDays = LinkedHashSet<LocalDate>()
        if (!canonical) {
            val rollups = try {
                rollupReadPort.read(metric, zone, start, today.atStartOfDay(zone).toInstant())
            } catch (_: Exception) { emptyList() }
            if (rollups.isNotEmpty()) {
                val fitByDay = rollups.filter { it.fit }
                    .groupBy { Instant.ofEpochMilli(it.startMs).atZone(zone).toLocalDate() }
                val liveByDay = rollups.filter { !it.fit }
                    .groupBy { Instant.ofEpochMilli(it.startMs).atZone(zone).toLocalDate() }
                val liveByDayRaw = liveRaw.asSequence().filter { it.second.isFinite() }
                    .groupBy { it.first.atZone(zone).toLocalDate() }
                val fitByDayRaw = fitRaw.asSequence().filter { it.second.isFinite() }
                    .groupBy { it.first.atZone(zone).toLocalDate() }
                var day = startDate
                while (day.isBefore(today)) {
                    val fitRows = fitByDay[day].orEmpty()
                    val liveRows = liveByDay[day].orEmpty()
                    if (fitRows.isNotEmpty() || liveRows.isNotEmpty()) {
                        // Rollups exist only for already compacted buckets without raw rows. Combine raw and rollup
                        // per source where exact, never mix both origins by summing; if both origins are present for
                        // the same day the FIT band day value wins (same rule as the catalogue's resting pulse).
                        val fitDay = rollupOrRawValue(metric, fitRows, fitByDayRaw[day].orEmpty())
                        val liveDay = if (liveRows.isNotEmpty()) {
                            rollupOrRawValue(metric, liveRows, liveByDayRaw[day].orEmpty())
                        } else if (day in rawPresentDays && day in liveByDayRaw) {
                            rawOnlyValue(metric, zone, day, liveByDayRaw[day].orEmpty())
                        } else null
                        val chosen = fitDay ?: liveDay
                        if (chosen != null && chosen.first.isFinite()) {
                            val hasRawInvolved = fitByDayRaw[day]?.isNotEmpty() == true || day in rawPresentDays
                            if (hasRawInvolved || day !in rawPresentDays) {
                                values[day] = chosen.first
                                counts[day] = chosen.second
                                rollupDays += day
                            }
                        }
                    }
                    day = day.plusDays(1)
                }
            }
        }
        return PeriodSeries(
            rawPoints = rawPoints,
            values = values,
            sampleCounts = counts,
            rawDays = rawPresentDays,
            rollupDays = rollupDays,
        )
    }

    /** Raw bounded observations for the complete-day window (same source/duplicate rules as [read]). */
    internal fun readPoints(
        metric: DashboardMeasurement,
        zone: ZoneId,
        today: LocalDate,
        days: Int = 60,
        now: Instant = Instant.now(),
    ): List<Pair<Instant, Double>> = readSeries(metric, zone, today, days, now).rawPoints

    companion object {
        /**
         * Clock-offset window for the cross-source live/FIT duplicate rule. The boundary itself is NOT inside the
         * window: readings exactly 5 minutes apart stay two measurements.
         */
        internal val LIVE_FIT_DUPLICATE_WINDOW: Duration = Duration.ofMinutes(5)

        /**
         * Metrics whose live and band streams describe the same instantaneous physiological reading and therefore may
         * carry the same physical measurement twice with a small clock offset between phone reception and band clock.
         * Resting pulse is a daily summary/device value and cumulative counters have different reset semantics, so they
         * are never paired across origins. FIT-to-FIT duplicates are already marked by `display_duplicate` in the
         * unified projection; exact live repeats are handled by the exact `(instant, value)` identity below.
         */
        internal val CROSS_SOURCE_DUPLICATE_METRICS: Set<DashboardMeasurement> = setOf(
            DashboardMeasurement.PULSE,
            DashboardMeasurement.OXYGEN,
            DashboardMeasurement.STRESS,
            DashboardMeasurement.RESPIRATION,
        )

        /**
         * Pure context-free merge: exact `(instant, value)` duplicates count once, but no cross-source clock-offset
         * pairing is attempted without metric/zone context (the 2-argument contract cannot prove eligibility).
         */
        internal fun mergeLiveAndFit(
            live: List<Pair<Instant, Double>>,
            fit: List<Pair<Instant, Double>>,
        ): List<Pair<Instant, Double>> {
            if (fit.isEmpty()) return live
            return (live + fit).distinct()
        }

        /**
         * Shared B6 contract for today and complete historical days: exact identity duplicates count once; an
         * unambiguous cross-source pairing is collapsed only for an eligible instantaneous gauge metric, when both
         * timestamps are on the same local calendar day, the values are equal, the strict offset is below
         * [LIVE_FIT_DUPLICATE_WINDOW] and the pairing is mutual-unique (exactly one candidate on each side). Ambiguous
         * candidates are kept transparently and stay in min/mean/max/count/coverage; readings across local midnight are
         * never paired. The order of logs/imports does not affect the result.
         */
        internal fun mergeLiveAndFit(
            metric: DashboardMeasurement,
            zone: ZoneId,
            live: List<Pair<Instant, Double>>,
            fit: List<Pair<Instant, Double>>,
        ): List<Pair<Instant, Double>> {
            val liveUnique = live.distinct()
            val liveExact = liveUnique.toHashSet()
            val fitUnique = fit.distinct().filter { it !in liveExact }
            if (fitUnique.isEmpty()) return liveUnique.sortedWith(compareBy({ it.first }, { it.second }))
            if (metric !in CROSS_SOURCE_DUPLICATE_METRICS) {
                return (liveUnique + fitUnique).sortedWith(compareBy({ it.first }, { it.second }))
            }
            val windowMs = LIVE_FIT_DUPLICATE_WINDOW.toMillis()
            val liveCandidates = Array(liveUnique.size) { ArrayList<Int>() }
            val fitCandidates = Array(fitUnique.size) { ArrayList<Int>() }
            for ((li, livePoint) in liveUnique.withIndex()) {
                if (!livePoint.second.isFinite()) continue
                val liveDay = livePoint.first.atZone(zone).toLocalDate()
                for ((fi, fitPoint) in fitUnique.withIndex()) {
                    if (!fitPoint.second.isFinite() || fitPoint.second != livePoint.second) continue
                    if (fitPoint.first.atZone(zone).toLocalDate() != liveDay) continue
                    val diff = kotlin.math.abs(fitPoint.first.toEpochMilli() - livePoint.first.toEpochMilli())
                    if (diff <= 0L || diff >= windowMs) continue
                    liveCandidates[li] += fi
                    fitCandidates[fi] += li
                }
            }
            val dropped = BooleanArray(fitUnique.size)
            for (fi in fitUnique.indices) {
                if (fitCandidates[fi].size != 1) continue
                val li = fitCandidates[fi].single()
                if (liveCandidates[li].size == 1) dropped[fi] = true
            }
            val out = ArrayList<Pair<Instant, Double>>(liveUnique.size + fitUnique.size)
            out += liveUnique
            for (fi in fitUnique.indices) if (!dropped[fi]) out += fitUnique[fi]
            return out.sortedWith(compareBy({ it.first }, { it.second }))
        }

        /** Exact day value from a mix of compacted rollup rows and remaining raw samples of the same source. */
        private fun rollupOrRawValue(
            metric: DashboardMeasurement,
            rows: List<DashboardRollupDay>,
            rawPoints: List<Pair<Instant, Double>>,
        ): Pair<Double, Int>? {
            val distinct = rawPoints.filter { it.second.isFinite() }.distinct()
            val byTime = distinct.groupBy { it.first }
            if (byTime.values.any { same -> same.map { it.second }.distinct().size > 1 }) return null
            val finiteRaw = distinct.map { it.second }
            if (rows.isEmpty()) {
                if (finiteRaw.isEmpty()) return null
                val value = when {
                    metric in TileInsightCalc.CUMULATIVE -> finiteRaw.max()
                    metric == DashboardMeasurement.RESTING_PULSE -> weightedMedian(finiteRaw.map { it to 1L }) ?: return null
                    else -> finiteRaw.average()
                }
                return value.takeIf { it.isFinite() }?.let { it to finiteRaw.size }
            }
            val count = finiteRaw.size.toLong() + rows.sumOf { it.count }
            if (count <= 0L) return null
            if (finiteRaw.isEmpty()) {
                return aggregateRollupDay(metric, rows)?.takeIf { it.isFinite() }
                    ?.let { it to count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
            }
            val value = when {
                metric in TileInsightCalc.CUMULATIVE -> maxOf(finiteRaw.maxOrNull() ?: Double.NEGATIVE_INFINITY, rows.maxOf { it.max })
                metric == DashboardMeasurement.RESTING_PULSE -> {
                    val weighted = ArrayList<Pair<Double, Long>>()
                    finiteRaw.forEach { weighted += it to 1L }
                    for (row in rows) {
                        if (row.min == row.max) weighted += row.min to row.count
                        else if (row.count == 2L) { weighted += row.min to 1L; weighted += row.max to 1L }
                        else if (finiteRaw.isEmpty() && row.count == 1L) weighted += row.min to 1L
                        else return null
                    }
                    weightedMedian(weighted) ?: return null
                }
                else -> {
                    val sum = finiteRaw.sum() + rows.sumOf { it.sum }
                    if (!sum.isFinite()) return null
                    sum / count.toDouble()
                }
            }
            return value.takeIf { it.isFinite() }?.let { it to count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
        }

        /** Raw-only day value for the live source; conflicts stay unavailable instead of falling back to rollups. */
        private fun rawOnlyValue(
            metric: DashboardMeasurement,
            zone: ZoneId,
            day: LocalDate,
            points: List<Pair<Instant, Double>>,
        ): Pair<Double, Int>? {
            val summary = DashboardDailyValues.summarizeDetailed(points, metric, zone, day, day.plusDays(1))
            val value = summary.values[day] ?: return null
            return value to (summary.sampleCounts[day] ?: 0)
        }

        private fun weightedMedian(entries: List<Pair<Double, Long>>): Double? {
            val sorted = entries.filter { it.second > 0L && it.first.isFinite() }.sortedBy { it.first }
            if (sorted.isEmpty()) return null
            val total = sorted.sumOf { it.second }
            fun at(index: Long): Double {
                var seen = 0L
                for ((value, weight) in sorted) {
                    if (index < seen + weight) return value
                    seen += weight
                }
                return sorted.last().first
            }
            return (at((total - 1) / 2) + at(total / 2)) / 2.0
        }

        /**
         * N1: only mathematically provable day values are derived from compacted day-tier rollups; no median is
         * invented. A resting-pulse day is usable only when all values are equal, there is one value/two values, or
         * every device rollup itself is a constant series (then the weighted median is exact); otherwise it stays
         * missing and the period coverage reflects the gap. If both origins have rollups, the FIT band rollup wins for
         * dual-source metrics (mirroring the catalogue rule for resting pulse); live and FIT counts are never summed,
         * preventing double counting. Other gauges use sum/count (exact sample mean); cumulative counters use max.
         */
        internal fun aggregateRollupDay(metric: DashboardMeasurement, rows: List<DashboardRollupDay>): Double? {
            if (rows.isEmpty()) return null
            if (metric == DashboardMeasurement.RESTING_PULSE) return exactRollupMedian(rows)
            val totalCount = rows.sumOf { it.count }
            if (totalCount <= 0L) return null
            return if (metric in TileInsightCalc.CUMULATIVE) {
                val max = rows.maxOf { it.max }
                max.takeIf { it.isFinite() }
            } else {
                val sum = rows.sumOf { it.sum }
                if (!sum.isFinite()) null else (sum / totalCount.toDouble()).takeIf { it.isFinite() }
            }
        }

        private fun exactRollupMedian(rows: List<DashboardRollupDay>): Double? {
            val total = rows.sumOf { it.count }
            if (total <= 0L) return null
            val globalMin = rows.minOf { it.min }
            val globalMax = rows.maxOf { it.max }
            if (total == 1L) return globalMin
            if (total == 2L) return (globalMin + globalMax) / 2.0
            if (globalMin == globalMax) return globalMin
            if (rows.any { it.min != it.max }) return null
            // Every row is a constant series (min == max), so the exact weighted median is computable.
            val sorted = rows.sortedBy { it.min }
            fun valueAt(index: Long): Double {
                var seen = 0L
                for (row in sorted) {
                    if (index < seen + row.count) return row.min
                    seen += row.count
                }
                return sorted.last().min
            }
            return (valueAt((total - 1) / 2) + valueAt(total / 2)) / 2.0
        }

        /** Reads admitted canonical observations of one explicitly selected device for [start, end). */
        internal fun readCanonicalObservations(
            context: Context,
            deviceId: String,
            metric: DashboardMeasurement,
            startInclusive: Instant,
            endExclusive: Instant,
        ): List<Pair<Instant, Double>> {
            if (!startInclusive.isBefore(endExclusive)) return emptyList()
            return try {
                CirqaDatabase(context).use { helper ->
                    helper.ensureHistoricalStoreCopied()
                    val reader = CanonicalDeviceObservationReader(context, rejectionObserver = null)
                    reader.readRange(
                        helper.readableDatabase, deviceId, metric.canonicalMetricKey(),
                        startInclusive.toEpochMilli(), endExclusive.toEpochMilli(),
                    ).map { Instant.ofEpochMilli(it.measuredAtMs) to it.normalizedValue }
                }
            } catch (_: Exception) { emptyList() }
        }
    }
}

/** Maps a dashboard measurement to the canonical historical observation metric key (single shared mapping). */
internal fun DashboardMeasurement.canonicalMetricKey(): String = when (this) {
    DashboardMeasurement.PULSE -> "heart_rate"
    DashboardMeasurement.RESTING_PULSE -> "resting_heart_rate"
    DashboardMeasurement.STEPS -> "steps"
    DashboardMeasurement.GOAL -> "step_goal"
    DashboardMeasurement.OXYGEN -> "spo2"
    DashboardMeasurement.RR -> "rr_ms"
    DashboardMeasurement.STRESS -> "stress"
    DashboardMeasurement.BODY_BATTERY -> "body_battery"
    DashboardMeasurement.RESPIRATION -> "respiration"
    DashboardMeasurement.CALORIES_TOTAL -> "calories_total"
    DashboardMeasurement.CALORIES_ACTIVE -> "active_calories"
    DashboardMeasurement.MODERATE -> "moderate_activity_minutes"
    DashboardMeasurement.VIGOROUS -> "vigorous_activity_minutes"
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

package de.pulselibre

import android.content.Context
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
 * - finite values only; records repeat only through their stable source record identity (never through equal
 *   time/value guesses; see [DashboardObservation]);
 * - conflicting different values at the exact same instant reject only that local day instead of inventing a value;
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

    fun summarizeObservations(
        observations: List<DashboardObservation>,
        metric: DashboardMeasurement,
        zone: ZoneId,
        startDate: LocalDate,
        endDateExclusive: LocalDate,
    ): Map<LocalDate, Double> = summarizeObservationsDetailed(observations, metric, zone, startDate, endDateExclusive).values

    /**
     * Legacy unidentifiable pair caller contract used by older unit/performance fixtures: exact same `(time,value)`
     * pairs in one anonymous series count once. Production readers use the [DashboardObservation] overload below.
     */
    fun summarizeDetailed(
        points: List<Pair<Instant, Double>>,
        metric: DashboardMeasurement,
        zone: ZoneId,
        startDate: LocalDate,
        endDateExclusive: LocalDate,
    ): DashboardDailySummary = summarizeValidated(
        points.distinct().mapIndexed { index, (time, value) ->
            DashboardObservation(DashboardObservationSource.LIVE, time, value, "legacy-pair:$index")
        },
        metric, zone, startDate, endDateExclusive,
    )

    fun summarizeObservationsDetailed(
        observations: List<DashboardObservation>,
        metric: DashboardMeasurement,
        zone: ZoneId,
        startDate: LocalDate,
        endDateExclusive: LocalDate,
    ): DashboardDailySummary = summarizeValidated(
        distinctDashboardObservations(observations), metric, zone, startDate, endDateExclusive,
    )

    private fun summarizeValidated(
        observations: List<DashboardObservation>,
        metric: DashboardMeasurement,
        zone: ZoneId,
        startDate: LocalDate,
        endDateExclusive: LocalDate,
    ): DashboardDailySummary {
        val valid = observations.mapNotNull { observation ->
            val value = observation.value
            if (!value.isFinite()) return@mapNotNull null
            val day = observation.time.atZone(zone).toLocalDate()
            if (day.isBefore(startDate) || !day.isBefore(endDateExclusive)) return@mapNotNull null
            Triple(day, observation.time, value)
        }
        if (valid.isEmpty()) return DashboardDailySummary(emptyMap(), emptyMap())
        val values = LinkedHashMap<LocalDate, Double>()
        val counts = LinkedHashMap<LocalDate, Int>()
        for ((day, rows) in valid.groupBy { it.first }) {
            val byTime = rows.groupBy { it.second }.mapValues { (_, same) -> same.map { it.third } }
            if (byTime.values.any { distinctValues -> distinctValues.distinct().size > 1 }) continue
            // Distinct record identities at the same time with the same value are separate measurements and must
            // remain separate samples for count/mean/median.
            val ordered = rows.sortedBy { it.second }.map { it.third }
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
 * rows are merged through [mergeLiveAndFitObservations], which collapses only identical stable record identities
 * (never equal time/value guesses). Distinct records with equal time/value remain separate measurements; missing
 * identities are kept rather than guessed equal. Compacted older days fall back to covered day-tier rollups (N1);
 * raw observations and rollups of the same origin are never double-counted, and different origins are combined
 * explicitly instead of silently dropping one (N9).
 */
internal class DashboardPeriodReader(
    private val context: Context,
    private val dailyValueReadPort: DailyValueReadPort = DatabaseDailyValueReadPort(context),
    private val selectionProvider: (Context) -> CanonicalDeviceSelection = { MeasurementDeviceSelectionStore.read(it) },
    private val rollupReadPort: DashboardRollupReadPort = DatabaseDashboardRollupReadPort(context),
    private val observationReadPort: DashboardObservationReadPort? = null,
    private val fitReaderFactory: (Context) -> FitHistoryReader = { FitHistoryReader(it) },
) {
    internal data class PeriodSeries(
        val rawObservations: List<DashboardObservation>,
        val values: Map<LocalDate, Double>,
        val sampleCounts: Map<LocalDate, Int>,
        val rawDays: Set<LocalDate>,
        val rollupDays: Set<LocalDate>,
    ) {
        /** Compatibility projection for callers that still consume bounded raw time/value pairs. */
        val rawPoints: List<Pair<Instant, Double>> get() = rawObservations.map { it.time to it.value }
    }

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
        var liveRaw: List<DashboardObservation> = emptyList()
        var fitRaw: List<DashboardObservation> = emptyList()
        val rawObservations = if (!start.isBefore(end)) emptyList() else if (canonical) {
            distinctDashboardObservations(
                readCanonicalObservations(context, selection.deviceId, metric, start, end),
            ).sortedWith(compareBy({ it.time }, { it.value }, { it.identity ?: "" }))
        } else {
            val live = ArrayList<DashboardObservation>()
            try {
                val observationPort = observationReadPort ?: (dailyValueReadPort as? DashboardObservationReadPort)
                live += if (observationPort != null) {
                    observationPort.readObserved(metric, start, end)
                } else {
                    legacyDashboardObservations(
                        DashboardObservationSource.LIVE,
                        dailyValueReadPort.read(metric, start, end),
                    )
                }
            } catch (_: Exception) { /* An unavailable reader stays empty, never invents days. */ }
            val fit = ArrayList<DashboardObservation>()
            val series = BandSeries.of(metric)
            if (series != null) {
                try {
                    fit += fitReaderFactory(context).dashboardObservations(series, start, end)
                } catch (_: Exception) { /* Band history is optional; keep valid live rows if it fails. */ }
            }
            liveRaw = distinctDashboardObservations(live)
            fitRaw = distinctDashboardObservations(fit)
            mergeDashboardObservations(liveRaw, fitRaw)
        }
        val summary = DashboardDailyValues.summarizeObservationsDetailed(rawObservations, metric, zone, startDate, today)
        val rawPresentDays = rawObservations.asSequence().mapNotNull { observation ->
            val value = observation.value
            if (!value.isFinite()) null else observation.time.atZone(zone).toLocalDate()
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
                val liveByDayRaw = liveRaw.asSequence().filter { it.value.isFinite() }
                    .groupBy { it.time.atZone(zone).toLocalDate() }
                val fitByDayRaw = fitRaw.asSequence().filter { it.value.isFinite() }
                    .groupBy { it.time.atZone(zone).toLocalDate() }
                var day = startDate
                while (day.isBefore(today)) {
                    val fitRawDay = fitByDayRaw[day].orEmpty()
                    val liveRawDay = liveByDayRaw[day].orEmpty()
                    // A rollup covers the complete local day for its origin. Never combine a rollup with raw
                    // rows of the same origin (would double count); combine raw/rollups of different origins
                    // explicitly instead of silently dropping one source (N9).
                    val fitRows = if (fitRawDay.isEmpty()) fitByDay[day].orEmpty() else emptyList()
                    val liveRows = if (liveRawDay.isEmpty()) liveByDay[day].orEmpty() else emptyList()
                    if (fitRows.isNotEmpty() || liveRows.isNotEmpty()) {
                        val rawDistinct = distinctDashboardObservations(liveRawDay + fitRawDay)
                        val combined = combinedDayValue(metric, rawDistinct, liveRows + fitRows)
                        if (combined == null) {
                            // Mixed rollup/raw state without an exact combined value stays unavailable
                            // instead of silently presenting only one origin as the day value.
                            values.remove(day)
                            counts.remove(day)
                        } else {
                            values[day] = combined.first
                            counts[day] = combined.second
                            rollupDays += day
                        }
                    }
                    day = day.plusDays(1)
                }
            }
        }
        return PeriodSeries(
            rawObservations = rawObservations,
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
         * Identity-aware merge for live (reception time) and FIT (measurement time) today/period observations.
         * Only identical stable record identities with identical content collapse; cross-source equal time/value
         * never implies identity and missing identities are preserved.
         */
        internal fun mergeLiveAndFitObservations(
            live: List<DashboardObservation>,
            fit: List<DashboardObservation>,
        ): List<DashboardObservation> = mergeDashboardObservations(live, fit)

        /**
         * Legacy unidentifiable pair adapter contract for older pure tests/callers. Without record identity no
         * measurement is removed: live and FIT entries (and equal time/value entries) are all retained and sorted.
         */
        internal fun mergeLiveAndFit(
            live: List<Pair<Instant, Double>>,
            fit: List<Pair<Instant, Double>>,
        ): List<Pair<Instant, Double>> =
            mergeDashboardObservations(
                legacyDashboardObservations(DashboardObservationSource.LIVE, live),
                legacyDashboardObservations(DashboardObservationSource.FIT, fit),
            ).map { it.time to it.value }

        internal fun mergeLiveAndFit(
            @Suppress("UNUSED_PARAMETER") metric: DashboardMeasurement,
            @Suppress("UNUSED_PARAMETER") zone: ZoneId,
            live: List<Pair<Instant, Double>>,
            fit: List<Pair<Instant, Double>>,
        ): List<Pair<Instant, Double>> = mergeLiveAndFit(live, fit)

        /**
         * N1/N9: combines raw observations and covered day-tier rollups across all sources for one local day.
         * Gauge mean = sum/count across raw samples and rollup counts (never a mean of means); counters take the
         * day maximum; resting pulse only produces a value when the combined weighted median is mathematically exact
         * (raw values plus rollup rows that are constant or have two known values), otherwise the day stays missing.
         */
        private fun combinedDayValue(
            metric: DashboardMeasurement,
            rawPoints: List<DashboardObservation>,
            rows: List<DashboardRollupDay>,
        ): Pair<Double, Int>? {
            val rawValues = rawPoints.asSequence().map { it.value }.filter { it.isFinite() }.toList()
            val validRows = rows.filter { row ->
                row.count > 0 && row.sum.isFinite() && row.min.isFinite() && row.max.isFinite() && row.max >= row.min
            }
            if (rawValues.isEmpty() && validRows.isEmpty()) return null
            val totalCount = rawValues.size.toLong() + validRows.sumOf { it.count }
            if (totalCount <= 0L) return null
            val count = totalCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val value: Double? = when {
                metric == DashboardMeasurement.RESTING_PULSE -> {
                    val entries = ArrayList<Pair<Double, Long>>(rawValues.size + validRows.size * 2)
                    rawValues.forEach { entries += it to 1L }
                    for (row in validRows) {
                        when {
                            row.min == row.max -> entries += row.min to row.count
                            row.count == 2L -> {
                                entries += row.min to 1L
                                entries += row.max to 1L
                            }
                            else -> return null
                        }
                    }
                    weightedMedian(entries)
                }
                metric in TileInsightCalc.CUMULATIVE -> maxOf(
                    rawValues.maxOrNull() ?: Double.NEGATIVE_INFINITY,
                    validRows.maxOfOrNull { it.max } ?: Double.NEGATIVE_INFINITY,
                )
                else -> {
                    val sum = rawValues.sum() + validRows.sumOf { it.sum }
                    if (!sum.isFinite()) null else sum / totalCount.toDouble()
                }
            }
            return value?.takeIf { it.isFinite() }?.let { it to count }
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
         * N1/N9: only mathematically provable day values are derived from compacted day-tier rollups; no median is
         * invented. Gauge mean = sum/count across all covered rows, cumulative counters = day maximum, resting pulse
         * only when the combined weighted median is exact (one/two values, constant series or two known values per
         * row); otherwise the day stays missing and coverage reflects the gap. Rows of different origins are combined
         * explicitly instead of preferring one source, matching [combinedDayValue] used by the period reader.
         */
        internal fun aggregateRollupDay(metric: DashboardMeasurement, rows: List<DashboardRollupDay>): Double? =
            combinedDayValue(metric, emptyList(), rows)?.first

        /** Reads admitted canonical observations of one explicitly selected device for [start, end). */
        internal fun readCanonicalObservations(
            context: Context,
            deviceId: String,
            metric: DashboardMeasurement,
            startInclusive: Instant,
            endExclusive: Instant,
        ): List<DashboardObservation> {
            if (!startInclusive.isBefore(endExclusive)) return emptyList()
            return try {
                CirqaDatabase(context).use { helper ->
                    helper.ensureHistoricalStoreCopied()
                    val reader = CanonicalDeviceObservationReader(context, rejectionObserver = null)
                    val metricKey = metric.canonicalMetricKey()
                    reader.readRange(
                        helper.readableDatabase, deviceId, metricKey,
                        startInclusive.toEpochMilli(), endExclusive.toEpochMilli(),
                    ).map { it.toDashboardObservation(deviceId, metricKey) }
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

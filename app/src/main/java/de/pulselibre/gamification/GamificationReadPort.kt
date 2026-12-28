package de.pulselibre.gamification

import android.content.Context
import de.pulselibre.DatabaseTrendCardReadPort
import de.pulselibre.MonitoringDailyTotals
import de.pulselibre.StepGoalSettings
import de.pulselibre.TrendCardReadPort
import de.pulselibre.TrendCardReadRequest
import de.pulselibre.TrendCardReadResult
import de.pulselibre.WeekSummary
import de.pulselibre.activities.ActivitiesReadPort
import de.pulselibre.activities.ActivityCatalog
import de.pulselibre.activities.ActivityHiddenStore
import de.pulselibre.activities.ActivityTypeStore
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.activities.FitSportType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One daily metric value with explicit completeness evidence; missing days are absent from the map. */
internal data class GamificationDailyValue(
    val value: Double?,
    val completeness: DayCompleteness,
)

/** Step goal inputs for one local day, kept separate by source so caps apply only to the dynamic device goal. */
internal data class DailyStepGoalInfo(
    val profileOwnSteps: Int? = null,
    val deviceDynamicSteps: Int? = null,
)

/**
 * Which source series a gamification read actually needs. Home/detail only read enabled streak metrics; challenges
 * only need activities and their bounded windows; suggestions only need the recent activity window. This prevents
 * full-history reads of unrelated trends/activities while keeping the complete history for real streak records.
 */
internal data class GamificationReadSpec(
    val from: LocalDate,
    val to: LocalDate,
    val zone: ZoneId,
    val today: LocalDate,
    val deviceToday: LocalDate,
    val includeActivities: Boolean = true,
    val includeSteps: Boolean = true,
    val includeStepGoals: Boolean = true,
    val includeActiveCalories: Boolean = true,
    val includeActiveMinutes: Boolean = true,
    /** Optional narrower activity window (inclusive local dates) inside [from]..[to]. */
    val activitiesFrom: LocalDate? = null,
    val activitiesTo: LocalDate? = null,
    /** Evaluation instant (epoch ms); readings after it are never used. */
    val nowEpochMs: Long = Long.MAX_VALUE,
    /** Device's local zone at evaluation time; only used to detect cross-zone cumulative counters. */
    val deviceZone: ZoneId = zone,
)

/** Validated product data for gamification, read through existing product read ports (never direct SQL from UI). */
internal data class GamificationSourceData(
    val activities: List<ActivityRecord> = emptyList(),
    val dailySteps: Map<LocalDate, GamificationDailyValue> = emptyMap(),
    val dailyActiveCalories: Map<LocalDate, GamificationDailyValue> = emptyMap(),
    val dailyActiveMinutes: Map<LocalDate, GamificationDailyValue> = emptyMap(),
    val dailyStepGoals: Map<LocalDate, DailyStepGoalInfo> = emptyMap(),
    val energyGoalSupported: Boolean = false,
    val energyLevelTargets: Map<LocalDate, Double> = emptyMap(),
)

internal fun interface GamificationReadPort {
    /**
     * Reads product data for [from]..[to] in the requested [zone]. [today] is the evaluation day in that zone
     * (so complete/partial classification matches the challenge's frozen timezone); [deviceToday] is the current
     * device-local day used only for forward-only profile step-goal migration.
     */
    fun read(from: LocalDate, to: LocalDate, zone: ZoneId, today: LocalDate, deviceToday: LocalDate): GamificationSourceData

    /** Default keeps simple fake ports source-compatible; the database adapter overrides this with narrow queries. */
    fun readFor(spec: GamificationReadSpec): GamificationSourceData =
        read(spec.from, spec.to, spec.zone, spec.today, spec.deviceToday)
}

/**
 * Combines existing read ports on a worker thread: band activities from [ActivitiesReadPort] (without profile
 * queries), daily steps/active calories/active minutes/step-goal history from [TrendCardReadPort] (which keeps the
 * canonical device selection and existing daily aggregations), and the forward-only own profile step-goal history
 * from [StepGoalSettings]. No new sport recognition, no metric formula duplicate.
 */
internal class DatabaseGamificationReadPort(
    private val context: Context,
    // The raw session table is read here; projection refresh is unnecessary because gamification skips profiles.
    private val activitiesPort: ActivitiesReadPort = DatabaseActivitiesReadPort(context, refreshProjection = {}),
    private val trendPort: TrendCardReadPort = DatabaseTrendCardReadPort(context),
) : GamificationReadPort {
    override fun read(
        from: LocalDate,
        to: LocalDate,
        zone: ZoneId,
        today: LocalDate,
        deviceToday: LocalDate,
    ): GamificationSourceData = readFor(GamificationReadSpec(from, to, zone, today, deviceToday))

    override fun readFor(spec: GamificationReadSpec): GamificationSourceData {
        val from = spec.from
        val to = spec.to
        val zone = spec.zone
        val today = spec.today
        require(!to.isBefore(from)) { "read end must not be before start" }
        val start = from.atStartOfDay(zone).toInstant()
        val endExclusive = to.plusDays(1).atStartOfDay(zone).toInstant()
        val completeDaysEnd = (if (to.isBefore(today)) to.plusDays(1) else today).atStartOfDay(zone).toInstant()

        val activities = if (!spec.includeActivities) emptyList() else {
            val activityFrom = maxOf(from, spec.activitiesFrom ?: from)
            val activityTo = minOf(to, spec.activitiesTo ?: to)
            if (activityTo.isBefore(activityFrom)) emptyList() else {
                val activityStartMs = activityFrom.atStartOfDay(zone).toInstant().toEpochMilli()
                val activityEndMs = activityTo.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val snapshot = activitiesPort.readRange(activityStartMs, activityEndMs) { true }
                snapshot.sessions.asSequence()
                    .filter { session ->
                        session.startMs >= activityStartMs && session.startMs < activityEndMs &&
                            session.startMs <= spec.nowEpochMs &&
                            session.durationSeconds > 0.0 &&
                            session.endMs - session.startMs >= ActivityCatalog.SHORT_MS &&
                            !ActivityHiddenStore.isHidden(context, session)
                    }
                    .map { session ->
                        val sport = ActivityTypeStore.get(context, session.preferenceKeys)
                            ?: FitSportType.of(session.sport) ?: SportIds.GENERIC
                        ActivityRecord(
                            sourceDeviceId = session.sourceDeviceId.ifBlank { "band" },
                            sourceRecordId = session.sourceRecordId.ifBlank { session.sessionKey },
                            sportId = sport,
                            startedAtMs = session.startMs,
                            // Only FIT total_moving_time is a proven moving duration; elapsed time is never substituted.
                            durationSeconds = session.movingSeconds,
                            distanceMeters = session.distanceMeters,
                            elapsedSeconds = session.durationSeconds,
                        )
                    }
                    .toList()
            }
        }

        val needsTrend = spec.includeSteps || spec.includeActiveCalories ||
            spec.includeActiveMinutes || spec.includeStepGoals
        val trend = if (needsTrend) trendPort.read(
            TrendCardReadRequest(
                historyStart = start,
                completeDaysEnd = completeDaysEnd,
                stepsWithTodayEnd = endExclusive,
                bandWeekStartMs = start.toEpochMilli(),
                bandWeekEndMs = endExclusive.toEpochMilli(),
                includeRestingPulse = false,
                includeStress = false,
                includeSteps = spec.includeSteps,
                includeActiveCalories = spec.includeActiveCalories,
                includeActiveMinutes = spec.includeActiveMinutes,
                includeStepGoals = spec.includeStepGoals,
            )
        ) else EMPTY_TREND
        val dailySteps = if (spec.includeSteps) {
            stepsByDay(
                trend.stepsRows, trend.stepsWithTodayRows, from, to, today, zone, trend.stepDayClosures,
                nowEpochMs = spec.nowEpochMs, deviceZone = spec.deviceZone,
            )
        } else emptyMap()
        val dailyActiveCalories = if (spec.includeActiveCalories) {
            activeCaloriesByDay(trend.activeCalories, from, to, today, zone, spec.nowEpochMs, spec.deviceZone)
        } else emptyMap()
        val dailyActiveMinutes = if (spec.includeActiveMinutes) {
            activeMinutesByDay(trend.moderateMinutes, trend.vigorousMinutes, from, to, today, zone, spec.nowEpochMs, spec.deviceZone)
        } else emptyMap()

        val dailyStepGoals = if (spec.includeStepGoals) {
            val profileHistory = StepGoalSettings.history(context, spec.deviceToday)
            stepGoalsForDays(trend.stepGoals, profileHistory, dailySteps, from, to, today, zone, spec.nowEpochMs)
        } else emptyMap()

        return GamificationSourceData(
            activities = activities,
            dailySteps = dailySteps,
            dailyActiveCalories = dailyActiveCalories,
            dailyActiveMinutes = dailyActiveMinutes,
            dailyStepGoals = dailyStepGoals,
            energyGoalSupported = false,
            energyLevelTargets = emptyMap(),
        )
    }

    companion object {
        private val EMPTY_TREND = TrendCardReadResult(
            restingPulseRows = emptyList(),
            stepsRows = emptyList(),
            stepsWithTodayRows = emptyList(),
            stressRows = emptyList(),
            activeCalories = emptyList(),
            moderateMinutes = emptyList(),
            vigorousMinutes = emptyList(),
            stepGoals = emptyList(),
        )

        private data class Reading(val at: Instant, val value: Double)

        private fun readings(
            rows: List<Pair<Instant, Double>>,
            fromDate: LocalDate,
            toDate: LocalDate,
            zone: ZoneId,
            nowEpochMs: Long = Long.MAX_VALUE,
        ): Map<LocalDate, List<Reading>> =
            rows.mapNotNull { (at, value) ->
                if (!value.isFinite() || value < 0.0 || at.toEpochMilli() > nowEpochMs) return@mapNotNull null
                val day = at.atZone(zone).toLocalDate()
                if (day.isBefore(fromDate) || day.isAfter(toDate)) return@mapNotNull null
                day to Reading(at, value)
            }.groupBy({ it.first }, { it.second })

        /** Conflicting simultaneous readings make the day unknown; otherwise the highest cumulative value is used. */
        private fun valueOf(readings: List<Reading>): Double? {
            if (readings.isEmpty()) return null
            if (readings.size == 1) return readings[0].value
            val conflicting = readings.groupBy { it.at }.values.any { sameTime -> sameTime.map { it.value }.distinct().size > 1 }
            if (conflicting) return null
            return readings.maxOf { it.value }
        }

        internal fun stepsByDay(
            completeRows: List<Pair<Instant, Double>>,
            withTodayRows: List<Pair<Instant, Double>>,
            from: LocalDate,
            to: LocalDate,
            today: LocalDate,
            zone: ZoneId,
            stepDayClosures: List<Instant> = emptyList(),
            nowEpochMs: Long = Long.MAX_VALUE,
            deviceZone: ZoneId = zone,
        ): Map<LocalDate, GamificationDailyValue> {
            // A measurement inside the "past" query window is not evidence of a complete day: the cumulative live
            // step counter may have advanced after the last sync without an observation. Only an explicit source
            // closure (or an observed cumulative value already at/above the goal in StreakEngine) can prove more
            // than a lower bound. Rows from both nested windows are combined for all observed days.
            val combined = readings(completeRows + withTodayRows, from, to, zone, nowEpochMs)
            val certified = stepDayClosures
                .filter { it.toEpochMilli() <= nowEpochMs }
                .map { it.atZone(zone).toLocalDate() }
                .toSet()
            val aligned = zone == deviceZone
            val result = LinkedHashMap<LocalDate, GamificationDailyValue>()
            for ((day, rows) in combined) {
                if (day.isAfter(today)) continue
                val value = cumulativeValue(rows)
                result[day] = when {
                    value == null -> GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                    day in certified -> GamificationDailyValue(value, DayCompleteness.COMPLETE)
                    // A cumulative counter reset at the device's local midnight cannot be assigned to another
                    // frozen calendar day by timestamp conversion alone. Without same-zone alignment or an explicit
                    // source closure the requested day stays unknown instead of borrowing a neighbouring day.
                    aligned -> GamificationDailyValue(value, DayCompleteness.PARTIAL)
                    else -> GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                }
            }
            return result
        }

        /** Highest cumulative value only when the counter never fell (a reset inside the day is ambiguity). */
        private fun cumulativeValue(readings: List<Reading>): Double? {
            if (readings.isEmpty()) return null
            if (readings.groupBy { it.at }.values.any { same -> same.map { it.value }.distinct().size > 1 }) return null
            val ordered = readings.sortedBy { it.at }
            if (ordered.zipWithNext().any { (a, b) -> b.value + 1e-9 < a.value }) return null
            return ordered.maxOf { it.value }
        }

        internal fun activeCaloriesByDay(
            samples: List<MonitoringDailyTotals.Sample>,
            from: LocalDate,
            to: LocalDate,
            today: LocalDate,
            zone: ZoneId,
            nowEpochMs: Long = Long.MAX_VALUE,
            deviceZone: ZoneId = zone,
        ): Map<LocalDate, GamificationDailyValue> {
            // Future-dated counter samples (clock skew/pre-filled data) never contribute to the current day.
            val observed = samples.filter { it.timeMs <= nowEpochMs }
            val valid = observed.filter { it.value.isFinite() && it.value >= 0.0 }
            val aligned = zone == deviceZone
            // A day with conflicting values at the same timestamp/type — or whose local-midnight reset/start
            // evidence itself is conflicting — never becomes a lower bound or a completed measurement. Identical
            // repeated rows remain legitimate same-value duplicates.
            val conflictingDays = valid
                .groupBy { MonitoringDailyTotals.dayOf(it.timeMs, zone) }
                .filterValues { daySamples ->
                    daySamples.groupBy { it.timeMs to it.activityType }.values.any { same ->
                        same.map { it.value }.distinct().size > 1
                    }
                }.keys.toSet()
            val conflictingStartDays = valid
                .filter { Instant.ofEpochMilli(it.timeMs).atZone(zone).toLocalTime() == java.time.LocalTime.MIDNIGHT }
                .groupBy { it.timeMs }
                .filterValues { atMidnight ->
                    atMidnight.groupBy { it.activityType }.values.any { same ->
                        same.map { it.value }.distinct().size > 1
                    }
                }.keys.map { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }.toSet()
            val totals = MonitoringDailyTotals.totals(observed, zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
            val result = LinkedHashMap<LocalDate, GamificationDailyValue>()
            // Missing days stay absent; only measured days inside the requested bounds are materialised.
            for (day in totals.keys.filter { !it.isBefore(from) && !it.isAfter(to) && !it.isAfter(today) }) {
                val total = totals.getValue(day)
                result[day] = when {
                    !total.monotonic || day in conflictingDays || day in conflictingStartDays || !aligned ->
                        GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                    // A cumulative counter reset at the device's local midnight proves the requested day's start
                    // only when the closing record at this day's local midnight is present. Otherwise timestamp
                    // conversion alone must not assign the whole counter to a frozen challenge calendar day.
                    day == today ->
                        if (total.startClosed) GamificationDailyValue(total.total, DayCompleteness.PARTIAL)
                        else GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                    // Historical completeness needs both the start boundary and the local-midnight closing record;
                    // a closing value alone can still contain carry-over from another device-local day.
                    total.closed && total.startClosed ->
                        GamificationDailyValue(total.total, DayCompleteness.COMPLETE)
                    total.startClosed -> GamificationDailyValue(total.total, DayCompleteness.PARTIAL)
                    else -> GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                }
            }
            return result
        }

        internal fun activeMinutesByDay(
            moderate: List<Pair<Long, Double>>,
            vigorous: List<Pair<Long, Double>>,
            from: LocalDate,
            to: LocalDate,
            today: LocalDate,
            zone: ZoneId,
            nowEpochMs: Long = Long.MAX_VALUE,
            deviceZone: ZoneId = zone,
        ): Map<LocalDate, GamificationDailyValue> {
            fun validRows(rows: List<Pair<Long, Double>>) =
                rows.filter { it.first <= nowEpochMs && it.second.isFinite() && it.second >= 0.0 }
            fun byDay(rows: List<Pair<Long, Double>>): Map<LocalDate, List<Pair<Long, Double>>> =
                rows.groupBy { Instant.ofEpochMilli(it.first).atZone(zone).toLocalDate() }
            fun closingConflictDays(rows: List<Pair<Long, Double>>): Set<LocalDate> =
                rows.groupBy { it.first }
                    .filterValues { same -> same.map { it.second }.distinct().size > 1 }
                    .keys.mapNotNull { ms ->
                        val local = Instant.ofEpochMilli(ms).atZone(zone)
                        if (local.toLocalTime() == java.time.LocalTime.MIDNIGHT) local.toLocalDate().minusDays(1) else null
                    }.toSet()
            fun closedDays(rows: List<Pair<Long, Double>>): Set<LocalDate> {
                val byTimestamp = rows.groupBy { it.first }
                return rows.mapNotNull { (ms, _) ->
                    val local = Instant.ofEpochMilli(ms).atZone(zone)
                    if (local.toLocalTime() == java.time.LocalTime.MIDNIGHT &&
                        byTimestamp[ms].orEmpty().map { it.second }.distinct().size == 1
                    ) local.toLocalDate().minusDays(1) else null
                }.toSet()
            }
            fun conflicting(rows: List<Pair<Long, Double>>): Boolean =
                rows.groupBy { it.first }.values.any { same -> same.map { it.second }.distinct().size > 1 }

            val aligned = zone == deviceZone
            val moderateRows = validRows(moderate)
            val vigorousRows = validRows(vigorous)
            val values = WeekSummary.activeMinutesDaily(moderateRows, vigorousRows, zone)
            val modByDay = byDay(moderateRows)
            val vigByDay = byDay(vigorousRows)
            val modClosed = closedDays(moderateRows)
            val vigClosed = closedDays(vigorousRows)
            val closureConflicts = closingConflictDays(moderateRows) + closingConflictDays(vigorousRows)
            val presentDays = (modByDay.keys + vigByDay.keys)
                .filter { !it.isBefore(from) && !it.isAfter(to) && !it.isAfter(today) }
                .toSet()
            val result = LinkedHashMap<LocalDate, GamificationDailyValue>()
            for (day in presentDays) {
                val mod = modByDay[day].orEmpty()
                val vig = vigByDay[day].orEmpty()
                val value = values[day]
                result[day] = when {
                    value == null || conflicting(mod) || conflicting(vig) || day in closureConflicts ->
                        GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                    day == today -> GamificationDailyValue(value, DayCompleteness.PARTIAL)
                    // Both moderate and vigorous counters must be available and both must have the band's local
                    // midnight closing record in the same device/challenge timezone. A day with only one counter,
                    // a cross-zone day, or conflicting closing records is partial/unknown, never a completed day.
                    aligned && mod.isNotEmpty() && vig.isNotEmpty() &&
                        day in modClosed && day in vigClosed ->
                        GamificationDailyValue(value, DayCompleteness.COMPLETE)
                    else -> GamificationDailyValue(value, DayCompleteness.PARTIAL)
                }
            }
            return result
        }

        /**
         * Latest valid step-goal reading per local day. Conflicting readings at the same latest instant stay
         * absent (unknown) rather than being guessed.
         */
        internal fun latestGoalPerDay(
            rows: List<Pair<Instant, Double>>,
            zone: ZoneId,
            nowEpochMs: Long = Long.MAX_VALUE,
        ): Map<LocalDate, Int> {
            val result = LinkedHashMap<LocalDate, Int>()
            rows.filter { it.first.toEpochMilli() <= nowEpochMs && it.second.isFinite() && it.second > 0.0 }
                .groupBy { it.first.atZone(zone).toLocalDate() }
                .forEach { (day, dayRows) ->
                    var latestTime = dayRows[0].first
                    for (row in dayRows) if (row.first.isAfter(latestTime)) latestTime = row.first
                    var value: Double? = null
                    var conflict = false
                    for (row in dayRows) {
                        if (row.first != latestTime) continue
                        if (value == null) value = row.second else if (value != row.second) conflict = true
                    }
                    if (!conflict && value != null) {
                        val rounded = kotlin.math.round(value)
                        if (rounded in 1.0..Int.MAX_VALUE.toDouble()) result[day] = rounded.toInt()
                    }
                }
            return result
        }

        private fun stepGoalsForDays(
            rows: List<Pair<Instant, Double>>,
            profileHistory: ProfileStepGoalHistory,
            dailySteps: Map<LocalDate, GamificationDailyValue>,
            from: LocalDate,
            to: LocalDate,
            today: LocalDate,
            zone: ZoneId,
            nowEpochMs: Long = Long.MAX_VALUE,
        ): Map<LocalDate, DailyStepGoalInfo> {
            val deviceGoals = latestGoalPerDay(rows, zone, nowEpochMs).filterKeys { !it.isBefore(from) && !it.isAfter(to) }
            val result = LinkedHashMap<LocalDate, DailyStepGoalInfo>()
            val entries = profileHistory.entries
            val firstOwn = entries.firstOrNull { it.steps != null }?.effectiveFrom
            if (firstOwn != null) {
                val earliestData = listOfNotNull(dailySteps.keys.minOrNull(), deviceGoals.keys.minOrNull()).minOrNull()
                // Small explicit read windows keep their complete per-day goal contract; for a huge empty-history
                // window only today can affect a streak (there are no observations to scan).
                val emptyFallback = if (java.time.temporal.ChronoUnit.DAYS.between(from, to) <= 400) from else today
                val startDay = maxOf(from, firstOwn, earliestData ?: emptyFallback)
                if (!startDay.isAfter(to)) {
                    var found = -1
                    while (found + 1 < entries.size && !entries[found + 1].effectiveFrom.isAfter(startDay)) found++
                    var day = startDay
                    while (!day.isAfter(to)) {
                        val own = if (found >= 0) entries[found].steps else null
                        val device = deviceGoals[day]
                        if (own != null || device != null) result[day] = DailyStepGoalInfo(own, device)
                        day = day.plusDays(1)
                        while (found + 1 < entries.size && !entries[found + 1].effectiveFrom.isAfter(day)) found++
                    }
                }
            }
            for ((day, device) in deviceGoals) {
                if (day !in result) result[day] = DailyStepGoalInfo(null, device)
            }
            return result
        }
    }
}

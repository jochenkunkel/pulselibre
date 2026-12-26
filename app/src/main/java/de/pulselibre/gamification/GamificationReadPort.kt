package de.pulselibre.gamification

import android.content.Context
import de.pulselibre.DatabaseTrendCardReadPort
import de.pulselibre.MonitoringDailyTotals
import de.pulselibre.StepGoalSettings
import de.pulselibre.TrendCardReadPort
import de.pulselibre.TrendCardReadRequest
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
}

/**
 * Combines existing read ports on a worker thread: band activities from [ActivitiesReadPort] (without profile
 * queries), daily steps/active calories/active minutes/step-goal history from [TrendCardReadPort] (which keeps the
 * canonical device selection and existing daily aggregations), and the forward-only own profile step-goal history
 * from [StepGoalSettings]. No new sport recognition, no metric formula duplicate.
 */
internal class DatabaseGamificationReadPort(
    private val context: Context,
    private val activitiesPort: ActivitiesReadPort = DatabaseActivitiesReadPort(context),
    private val trendPort: TrendCardReadPort = DatabaseTrendCardReadPort(context),
) : GamificationReadPort {
    override fun read(
        from: LocalDate,
        to: LocalDate,
        zone: ZoneId,
        today: LocalDate,
        deviceToday: LocalDate,
    ): GamificationSourceData {
        require(!to.isBefore(from)) { "read end must not be before start" }
        val start = from.atStartOfDay(zone).toInstant()
        val endExclusive = to.plusDays(1).atStartOfDay(zone).toInstant()
        val startMs = start.toEpochMilli()
        val endMs = endExclusive.toEpochMilli()
        // Complete-day window ends at the start of today; today stays a running (partial) day.
        val completeDaysEnd = (if (to.isBefore(today)) to.plusDays(1) else today).atStartOfDay(zone).toInstant()

        // Reuse the activities read port; excluded(true) skips all activity profile queries (not needed here).
        val snapshot = activitiesPort.read { true }
        val activities = snapshot.sessions.asSequence()
            .filter { session ->
                session.startMs >= startMs && session.startMs < endMs &&
                    session.durationSeconds > 0.0 &&
                    session.endMs - session.startMs >= ActivityCatalog.SHORT_MS &&
                    !ActivityHiddenStore.isHidden(context, session)
            }
            .map { session ->
                val sport = ActivityTypeStore.get(context, session.sessionKey, session.legacyKey)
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

        val trend = trendPort.read(
            TrendCardReadRequest(
                historyStart = start,
                completeDaysEnd = completeDaysEnd,
                stepsWithTodayEnd = endExclusive,
                bandWeekStartMs = startMs,
                bandWeekEndMs = endMs,
            )
        )
        val dailySteps = stepsByDay(trend.stepsRows, trend.stepsWithTodayRows, from, to, today, zone)
        val dailyActiveCalories = activeCaloriesByDay(trend.activeCalories, from, to, today, zone)
        val dailyActiveMinutes = activeMinutesByDay(trend.moderateMinutes, trend.vigorousMinutes, from, to, today, zone)

        val profileHistory = StepGoalSettings.history(context, deviceToday)
        val deviceGoals = latestGoalPerDay(trend.stepGoals, zone).filterKeys { !it.isBefore(from) && !it.isAfter(to) }
        val dailyStepGoals = LinkedHashMap<LocalDate, DailyStepGoalInfo>()
        var day = from
        while (!day.isAfter(to)) {
            val own = profileHistory.resolve(day)
            val device = deviceGoals[day]
            if (own != null || device != null) dailyStepGoals[day] = DailyStepGoalInfo(own, device)
            day = day.plusDays(1)
        }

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
        private data class Reading(val at: Instant, val value: Double)

        private fun readings(rows: List<Pair<Instant, Double>>, fromDate: LocalDate, toDate: LocalDate, zone: ZoneId): Map<LocalDate, List<Reading>> =
            rows.mapNotNull { (at, value) ->
                if (!value.isFinite() || value < 0.0) return@mapNotNull null
                val day = at.atZone(zone).toLocalDate()
                if (day.isBefore(fromDate) || day.isAfter(toDate)) return@mapNotNull null
                day to Reading(at, value)
            }.groupBy({ it.first }, { it.second })

        /** Conflicting simultaneous readings make the day unknown; otherwise the highest cumulative value is used. */
        private fun valueOf(readings: List<Reading>): Double? {
            if (readings.isEmpty()) return null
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
        ): Map<LocalDate, GamificationDailyValue> {
            val complete = readings(completeRows, from, to, zone)
            val extended = readings(withTodayRows, from, to, zone)
            val result = LinkedHashMap<LocalDate, GamificationDailyValue>()
            var day = from
            while (!day.isAfter(to)) {
                val completeDayRows = complete[day].orEmpty()
                val extendedDayRows = extended[day].orEmpty()
                if (day == today) {
                    if (extendedDayRows.isNotEmpty()) {
                        val value = valueOf(extendedDayRows)
                        result[day] = if (value == null) GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                        else GamificationDailyValue(value, DayCompleteness.PARTIAL)
                    }
                } else if (day.isBefore(today)) {
                    if (completeDayRows.isNotEmpty()) {
                        val value = valueOf(completeDayRows)
                        result[day] = if (value == null) GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                        else GamificationDailyValue(value, DayCompleteness.COMPLETE)
                    } else if (extendedDayRows.isNotEmpty()) {
                        // Observed past day without complete-window evidence: partially observed, never complete.
                        val value = valueOf(extendedDayRows)
                        result[day] = if (value == null) GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                        else GamificationDailyValue(value, DayCompleteness.PARTIAL)
                    }
                }
                day = day.plusDays(1)
            }
            return result
        }

        internal fun activeCaloriesByDay(
            samples: List<MonitoringDailyTotals.Sample>,
            from: LocalDate,
            to: LocalDate,
            today: LocalDate,
            zone: ZoneId,
        ): Map<LocalDate, GamificationDailyValue> {
            val totals = MonitoringDailyTotals.totals(samples, zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
            val result = LinkedHashMap<LocalDate, GamificationDailyValue>()
            var day = from
            while (!day.isAfter(to)) {
                val total = totals[day]
                if (total != null && !day.isAfter(today)) {
                    result[day] = when {
                        !total.monotonic -> GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                        day == today -> GamificationDailyValue(total.total, DayCompleteness.PARTIAL)
                        else -> GamificationDailyValue(total.total, DayCompleteness.COMPLETE)
                    }
                }
                day = day.plusDays(1)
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
        ): Map<LocalDate, GamificationDailyValue> {
            val values = WeekSummary.activeMinutesDaily(moderate, vigorous, zone)
            val presentDays = (moderate.asSequence() + vigorous.asSequence())
                .map { Instant.ofEpochMilli(it.first).atZone(zone).toLocalDate() }
                .filter { !it.isBefore(from) && !it.isAfter(to) }
                .toSet()
            val result = LinkedHashMap<LocalDate, GamificationDailyValue>()
            var day = from
            while (!day.isAfter(to)) {
                if (day in presentDays && !day.isAfter(today)) {
                    val value = values[day]
                    result[day] = when {
                        value == null -> GamificationDailyValue(null, DayCompleteness.UNKNOWN)
                        day == today -> GamificationDailyValue(value, DayCompleteness.PARTIAL)
                        else -> GamificationDailyValue(value, DayCompleteness.COMPLETE)
                    }
                }
                day = day.plusDays(1)
            }
            return result
        }

        /**
         * Latest valid step-goal reading per local day. Conflicting readings at the same latest instant stay
         * absent (unknown) rather than being guessed.
         */
        internal fun latestGoalPerDay(rows: List<Pair<Instant, Double>>, zone: ZoneId): Map<LocalDate, Int> {
            val result = LinkedHashMap<LocalDate, Int>()
            rows.filter { it.second.isFinite() && it.second > 0.0 }
                .groupBy { it.first.atZone(zone).toLocalDate() }
                .forEach { (day, dayRows) ->
                    val latestTime = dayRows.maxOf { it.first }
                    val values = dayRows.filter { it.first == latestTime }.map { it.second }.distinct()
                    if (values.size == 1) {
                        val rounded = values.single().let { kotlin.math.round(it) }
                        if (rounded in 1.0..Int.MAX_VALUE.toDouble()) result[day] = rounded.toInt()
                    }
                }
            return result
        }
    }
}

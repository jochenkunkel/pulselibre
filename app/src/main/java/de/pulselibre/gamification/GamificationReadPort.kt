package de.pulselibre.gamification

import android.content.Context
import de.pulselibre.DailyAggregation
import de.pulselibre.DatabaseTrendCardReadPort
import de.pulselibre.SpO2DisplaySettings
import de.pulselibre.TrendCardReadPort
import de.pulselibre.TrendCardReadRequest
import de.pulselibre.WeekSummary
import de.pulselibre.activities.ActivitiesReadPort
import de.pulselibre.activities.ActivityCatalog
import de.pulselibre.activities.ActivityHiddenStore
import de.pulselibre.activities.ActivityTypeStore
import de.pulselibre.activities.DatabaseActivitiesReadPort
import de.pulselibre.activities.FitSportType
import de.pulselibre.localStepGoal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Validated product data for gamification, read through existing product read ports (never direct SQL from UI). */
internal data class GamificationSourceData(
    val activities: List<ActivityRecord>,
    val dailySteps: Map<LocalDate, Double?>,
    val dailyActiveCalories: Map<LocalDate, Double?>,
    val dailyActiveMinutes: Map<LocalDate, Double?>,
    /** Effective daily step goal (own setting takes precedence over device goal); missing days stay absent. */
    val effectiveDailyStepGoals: Map<LocalDate, Int>,
    val energyGoalSupported: Boolean = false,
    val energyLevelTargets: Map<LocalDate, Double> = emptyMap(),
)

internal fun interface GamificationReadPort {
    fun read(from: LocalDate, to: LocalDate, zone: ZoneId): GamificationSourceData
}

/**
 * Combines existing read ports on a worker thread: band activities from [ActivitiesReadPort] (without profile
 * queries), daily steps/active calories/active minutes/step-goal history from [TrendCardReadPort] (which keeps the
 * canonical device selection and existing daily aggregations). No new sport recognition, no metric formula duplicate.
 */
internal class DatabaseGamificationReadPort(
    private val context: Context,
    private val activitiesPort: ActivitiesReadPort = DatabaseActivitiesReadPort(context, refreshProjection = null),
    private val trendPort: TrendCardReadPort = DatabaseTrendCardReadPort(context, includeBandStressProjection = false),
    private val localStepGoalRaw: () -> String? = {
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).getString("step_goal", null)
    },
) : GamificationReadPort {
    override fun read(from: LocalDate, to: LocalDate, zone: ZoneId): GamificationSourceData {
        require(!to.isBefore(from)) { "read end must not be before start" }
        val start = from.atStartOfDay(zone).toInstant()
        val endExclusive = to.plusDays(1).atStartOfDay(zone).toInstant()
        val startMs = start.toEpochMilli()
        val endMs = endExclusive.toEpochMilli()

        // Reuse the activities read port; excluded(true) skips all activity profile queries (not needed here).
        val snapshot = activitiesPort.read { true }
        val activities = snapshot.sessions.asSequence()
            .filter { session ->
                session.startMs >= startMs && session.startMs < endMs &&
                    session.durationSeconds > 0.0 &&
                    session.endMs - session.startMs >= ActivityCatalog.SHORT_MS &&
                    !ActivityHiddenStore.isHidden(context, "band:${session.startMs}")
            }
            .map { session ->
                val key = "band:${session.startMs}"
                val sport = ActivityTypeStore.get(context, key) ?: FitSportType.of(session.sport) ?: SportIds.GENERIC
                ActivityRecord(
                    sourceDeviceId = "band",
                    sourceRecordId = key,
                    sportId = sport,
                    startedAtMs = session.startMs,
                    durationSeconds = session.durationSeconds,
                    distanceMeters = session.distanceMeters,
                    activeCaloriesKcal = session.calories,
                )
            }
            .toList()

        val trend = trendPort.read(
            TrendCardReadRequest(
                historyStart = start,
                completeDaysEnd = endExclusive,
                stepsWithTodayEnd = endExclusive,
                bandWeekStartMs = startMs,
                bandWeekEndMs = endMs,
            )
        )
        val steps = DailyAggregation.group(trend.stepsWithTodayRows, zone, steps = true)
        val activeCalories = WeekSummary.activeKcalDaily(trend.activeCalories, zone)
        val activeMinutes = WeekSummary.activeMinutesDaily(trend.moderateMinutes, trend.vigorousMinutes, zone)
        val localGoal = localStepGoal(localStepGoalRaw())
        val deviceGoals = latestGoalPerDay(trend.stepGoals, zone).filterKeys { !it.isBefore(from) && !it.isAfter(to) }
        val effectiveGoals = if (localGoal != null) {
            generateSequence(from) { day -> day.plusDays(1) }.takeWhile { !it.isAfter(to) }.associateWith { localGoal }
        } else deviceGoals

        return GamificationSourceData(
            activities = activities,
            dailySteps = steps.filterKeys { !it.isBefore(from) && !it.isAfter(to) },
            dailyActiveCalories = activeCalories.filterKeys { !it.isBefore(from) && !it.isAfter(to) },
            dailyActiveMinutes = activeMinutes.filterKeys { !it.isBefore(from) && !it.isAfter(to) },
            effectiveDailyStepGoals = effectiveGoals,
            energyGoalSupported = false,
            energyLevelTargets = emptyMap(),
        )
    }

    companion object {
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

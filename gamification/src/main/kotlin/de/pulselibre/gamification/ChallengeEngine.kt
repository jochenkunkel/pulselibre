package de.pulselibre.gamification

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One validated activity record as delivered by the product's activity read path. */
data class ActivityRecord(
    val sourceDeviceId: String,
    val sourceRecordId: String,
    val sportId: Int,
    /** Session start in Unix epoch milliseconds. */
    val startedAtMs: Long,
    /** Session duration in seconds; a session without a valid positive duration is not a valid activity. */
    val durationSeconds: Double?,
    val distanceMeters: Double? = null,
    /** Explicitly active calories of the session (never total energy or a deficit). */
    val activeCaloriesKcal: Double? = null,
)

/** Daily step counter for one local calendar day. [steps] null means unknown, never zero. */
data class DailyStepRecord(val day: LocalDate, val steps: Long?)

/** All source data available for challenge evaluation. Entries may be unsorted or duplicated; the engine normalises. */
data class ChallengeData(
    val activities: List<ActivityRecord> = emptyList(),
    val dailySteps: Map<LocalDate, DailyStepRecord> = emptyMap(),
) {
    companion object {
        val EMPTY = ChallengeData()
    }
}

/** A rule frozen at acceptance: immutable goals, thresholds, window and local time zone. */
data class ChallengeSnapshot(
    val instanceId: String,
    val schemaVersion: Int = ChallengeRule.SCHEMA_VERSION,
    val rule: ChallengeRule,
    val window: CalendarWindow,
    val zoneId: String,
    val acceptedAtEpochMs: Long,
) {
    val startEpochMs: Long get() = window.startMillis(ZoneId.of(zoneId))
    val endExclusiveEpochMs: Long get() = window.endExclusiveMillis(ZoneId.of(zoneId))

    init {
        require(ChallengeRule.isValidId(instanceId)) { "invalid instanceId '$instanceId'" }
        require(schemaVersion in ChallengeMigrations.LEGACY_RULE_VERSION..ChallengeRule.SCHEMA_VERSION) {
            "unsupported challenge snapshot schemaVersion $schemaVersion"
        }
        require(rule.schemaVersion == schemaVersion) {
            "snapshot and rule schema versions must match"
        }
    }
}

sealed interface AcceptanceResult {
    data class Accepted(val snapshot: ChallengeSnapshot, val series: List<ChallengeSnapshot>) : AcceptanceResult
    data class Rejected(val errors: List<String>) : AcceptanceResult
}

object ChallengeSnapshots {
    /**
     * Validates and freezes a rule. Accepted snapshots never change afterwards: later template or preference changes
     * do not alter goals, thresholds or the window.
     */
    fun accept(
        rule: ChallengeRule,
        anchor: LocalDate,
        zoneId: ZoneId,
        acceptedAtEpochMs: Long,
        instanceId: String = rule.ruleId,
        validator: ChallengeRuleValidator = ChallengeRuleValidator(),
    ): AcceptanceResult {
        val errors = validator.validate(rule)
        val capability = validator.capability(rule)
        if (errors.isNotEmpty()) return AcceptanceResult.Rejected(errors)
        if (!capability.supported) return AcceptanceResult.Rejected(capability.reasons)
        if (!ChallengeRule.isValidId(instanceId)) return AcceptanceResult.Rejected(listOf("invalid instanceId '$instanceId'"))
        val snapshot = ChallengeSnapshot(
            instanceId = instanceId,
            rule = rule,
            window = CalendarWindows.resolve(rule.period, anchor),
            zoneId = zoneId.id,
            acceptedAtEpochMs = acceptedAtEpochMs,
        )
        val count = if (rule.repetition.enabled) rule.repetition.maxInstances else 1
        val series = buildList {
            var current = snapshot
            add(current)
            repeat(count - 1) {
                val spec = rule.period
                val next = CalendarWindows.next(spec, current.window)
                current = current.copy(
                    instanceId = "${rule.ruleId}@${next.start.toEpochDay()}",
                    window = next,
                )
                add(current)
            }
        }
        return AcceptanceResult.Accepted(snapshot, series)
    }
}

enum class GoalState { SATISFIED, OPEN, UNKNOWN }

/** Progress of one goal. [current] contains only validated known values; unknown data is flagged separately. */
data class GoalProgress(
    val goalId: String,
    val kind: GoalKind,
    val current: Double,
    val target: Double,
    val satisfied: Boolean,
    val ratio: Double,
    val hasUnknownData: Boolean,
    val qualifyingActivities: Int = 0,
) {
    val state: GoalState get() = when {
        satisfied -> GoalState.SATISFIED
        hasUnknownData -> GoalState.UNKNOWN
        else -> GoalState.OPEN
    }
}

enum class ChallengeStatus { NOT_STARTED, IN_PROGRESS, REACHED, EXPIRED }

data class ChallengeEvaluation(
    val snapshot: ChallengeSnapshot,
    val status: ChallengeStatus,
    val goals: List<GoalProgress>,
    /** Minimum completion ratio across all goals; below 1.0 unless every goal is satisfied. */
    val achievementRatio: Double,
    val medal: MedalTier,
    val hasUnknownData: Boolean,
    val countedActivities: Int,
    val countedDays: Int,
    val remainingMs: Long,
)

/**
 * Generic, declarative challenge engine. Every valid combination of [GoalSpec]s is evaluated by the same code; no
 * per-template evaluation classes exist. Output is deterministic for the same inputs and zone.
 */
object ChallengeEngine {
    fun evaluate(
        snapshot: ChallengeSnapshot,
        data: ChallengeData,
        nowEpochMs: Long,
        validator: ChallengeRuleValidator = ChallengeRuleValidator(),
    ): ChallengeEvaluation {
        require(snapshot.schemaVersion == ChallengeRule.SCHEMA_VERSION) {
            "unsupported challenge snapshot schemaVersion ${snapshot.schemaVersion}"
        }
        val validationErrors = validator.validate(snapshot.rule)
        require(validationErrors.isEmpty()) { "snapshot rule is invalid: ${validationErrors.joinToString("; ")}" }
        val capability = validator.capability(snapshot.rule)
        require(capability.supported) { "snapshot rule is unsupported: ${capability.reasons.joinToString("; ")}" }
        val zone = ZoneId.of(snapshot.zoneId)
        val window = snapshot.window
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
        val notStarted = nowEpochMs < snapshot.startEpochMs

        // Future-dated records (clock skew or pre-filled data) never count before they happened.
        val clean = normaliseActivities(data.activities).filter { it.startedAtMs <= nowEpochMs }
        val inWindow = clean.filter { activity ->
            val day = Instant.ofEpochMilli(activity.startedAtMs).atZone(zone).toLocalDate()
            day in window
        }
        val steps = normaliseSteps(data.dailySteps)

        val progress = snapshot.rule.goals.map { goal ->
            evaluateGoal(goal, inWindow, steps, window, zone, today)
        }
        val allSatisfied = !notStarted && progress.isNotEmpty() && progress.all { it.satisfied }
        val minRatio = progress.minOfOrNull { it.ratio } ?: 0.0
        val medal = if (allSatisfied) snapshot.rule.medals.tierFor(minRatio) else MedalTier.NONE
        val status = when {
            notStarted -> ChallengeStatus.NOT_STARTED
            allSatisfied -> ChallengeStatus.REACHED
            nowEpochMs >= snapshot.endExclusiveEpochMs -> ChallengeStatus.EXPIRED
            else -> ChallengeStatus.IN_PROGRESS
        }
        return ChallengeEvaluation(
            snapshot = snapshot,
            status = status,
            goals = progress,
            achievementRatio = minRatio,
            medal = medal,
            hasUnknownData = progress.any { it.hasUnknownData },
            countedActivities = inWindow.size,
            countedDays = inWindow.map { Instant.ofEpochMilli(it.startedAtMs).atZone(zone).toLocalDate() }.toSet().size,
            remainingMs = (snapshot.endExclusiveEpochMs - nowEpochMs).coerceAtLeast(0L),
        )
    }

    /**
     * Removes invalid activities and deterministic duplicates. A session needs a valid start, a non-negative sport
     * and a finite positive duration. Identical sessions reported by several devices (same sport and start) count
     * once; metrics missing on the representative are taken from the duplicate deterministically.
     */
    internal fun normaliseActivities(activities: List<ActivityRecord>): List<ActivityRecord> {
        val valid = activities.filter { a ->
            a.startedAtMs >= 0L && a.sportId >= 0 &&
                a.durationSeconds?.let { it.isFinite() && it > 0.0 } == true &&
                (a.distanceMeters == null || (a.distanceMeters.isFinite() && a.distanceMeters >= 0.0)) &&
                (a.activeCaloriesKcal == null || (a.activeCaloriesKcal.isFinite() && a.activeCaloriesKcal >= 0.0))
        }
        val grouped = valid.groupBy { it.sportId to it.startedAtMs }
        return grouped.values.map { group ->
            val ordered = group.sortedWith(compareBy<ActivityRecord> { it.sourceDeviceId }.thenBy { it.sourceRecordId })
                .distinctBy { "${it.sourceDeviceId}|${it.sourceRecordId}|${it.durationSeconds}" }
            val first = ordered.first()
            first.copy(
                distanceMeters = ordered.firstNotNullOfOrNull { it.distanceMeters },
                activeCaloriesKcal = ordered.firstNotNullOfOrNull { it.activeCaloriesKcal },
            )
        }.sortedWith(compareBy<ActivityRecord> { it.startedAtMs }.thenBy { it.sportId }.thenBy { it.sourceDeviceId })
    }

    internal fun normaliseSteps(dailySteps: Map<LocalDate, DailyStepRecord>): Map<LocalDate, Long?> =
        dailySteps.mapValues { (_, record) -> record.steps?.takeIf { it >= 0L } }

    private fun evaluateGoal(
        goal: GoalSpec,
        activities: List<ActivityRecord>,
        dailySteps: Map<LocalDate, Long?>,
        window: CalendarWindow,
        zone: ZoneId,
        today: LocalDate,
    ): GoalProgress {
        val sportMatching = activities.filter { goal.matchesSport(it.sportId) }
        var minimumUnknown = false
        val qualifying = sportMatching.filter { activity ->
            val durationOk = when (val min = goal.minActivityDurationSeconds) {
                null -> true
                else -> {
                    val actual = activity.durationSeconds
                    if (actual == null) { minimumUnknown = true; false } else actual + EPSILON >= min
                }
            }
            val distanceOk = when (val min = goal.minActivityDistanceMeters) {
                null -> true
                else -> {
                    val actual = activity.distanceMeters
                    if (actual == null) { minimumUnknown = true; false } else actual + EPSILON >= min
                }
            }
            val caloriesOk = when (val min = goal.minActivityCaloriesKcal) {
                null -> true
                else -> {
                    val actual = activity.activeCaloriesKcal
                    if (actual == null) { minimumUnknown = true; false } else actual + EPSILON >= min
                }
            }
            durationOk && distanceOk && caloriesOk
        }
        fun result(current: Double, unknown: Boolean, qualifyingCount: Int = qualifying.size): GoalProgress {
            val effectiveUnknown = unknown || minimumUnknown
            val target = goal.target
            val ratio = if (target > 0.0) current / target else 0.0
            return GoalProgress(
                goalId = goal.id,
                kind = goal.kind,
                current = current,
                target = target,
                satisfied = current + EPSILON >= target,
                ratio = ratio,
                hasUnknownData = effectiveUnknown,
                qualifyingActivities = qualifyingCount,
            )
        }
        return when (goal.kind) {
            GoalKind.ACTIVITY_COUNT -> result(qualifying.size.toDouble(), false)
            GoalKind.TOTAL_DISTANCE_METERS -> {
                val missing = qualifying.any { it.distanceMeters == null }
                result(qualifying.sumOf { it.distanceMeters ?: 0.0 }, missing)
            }
            GoalKind.TOTAL_DURATION_SECONDS -> {
                val missing = qualifying.any { it.durationSeconds == null }
                result(qualifying.sumOf { it.durationSeconds ?: 0.0 }, missing)
            }
            GoalKind.ACTIVE_CALORIES_KCAL -> {
                val missing = qualifying.any { it.activeCaloriesKcal == null }
                result(qualifying.sumOf { it.activeCaloriesKcal ?: 0.0 }, missing)
            }
            GoalKind.STEPS -> {
                var sum = 0L
                var unknown = false
                // Only elapsed local days (including the running current day) may contribute; future days never count.
                val elapsedEndExclusive = if (window.endExclusive.isBefore(today.plusDays(1))) window.endExclusive else today.plusDays(1)
                var day = window.start
                while (day.isBefore(elapsedEndExclusive)) {
                    val value = dailySteps[day]
                    if (value == null) unknown = true else sum += value
                    day = day.plusDays(1)
                }
                result(sum.toDouble(), unknown, qualifyingCount = 0)
            }
            GoalKind.DISTINCT_SPORTS -> {
                val known = qualifying.map { it.sportId }.filter { it != SportIds.GENERIC }.toSet()
                val unknown = qualifying.any { it.sportId == SportIds.GENERIC } || known.isEmpty()
                result(known.size.toDouble(), unknown)
            }
            GoalKind.DISTINCT_ACTIVE_DAYS -> {
                val days = qualifying.map { Instant.ofEpochMilli(it.startedAtMs).atZone(zone).toLocalDate() }.toSet()
                result(days.size.toDouble(), false, qualifyingCount = qualifying.size)
            }
            GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> {
                val minPerSport = goal.perSportMinActivities ?: 1
                val bySport = qualifying.filter { it.sportId != SportIds.GENERIC }.groupBy { it.sportId }
                val enough = bySport.count { (_, list) -> list.size >= minPerSport }
                val unknown = qualifying.any { it.sportId == SportIds.GENERIC } ||
                    bySport.any { (_, list) -> list.size < minPerSport }
                result(enough.toDouble(), unknown)
            }
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> {
                val metric = goal.singleActivityMetric ?: SingleActivityMetric.DISTANCE_METERS
                val values = qualifying.map {
                    when (metric) {
                        SingleActivityMetric.DISTANCE_METERS -> it.distanceMeters
                        SingleActivityMetric.DURATION_SECONDS -> it.durationSeconds
                    }
                }
                val unknown = values.any { it == null }
                result(values.filterNotNull().maxOrNull() ?: 0.0, unknown)
            }
        }
    }

    private const val EPSILON = 1e-9
}

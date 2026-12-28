package de.pulselibre.gamification

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * Pure, Android-free gamification domain (Issues #1381 and #1379).
 *
 * The challenge model is declarative and versioned: every challenge is a [ChallengeRule] made of AND-combined
 * [GoalSpec]s. New challenges are data, never new evaluation code. Values are only taken from validated inputs;
 * unknown data is never treated as zero or success.
 */

/** Stable FIT sport identifiers (same codes as the product catalogue, no dependency on Android resources). */
object SportIds {
    const val GENERIC = 0
    const val RUNNING = 1
    const val CYCLING = 2
    const val TRANSITION = 3
    const val FITNESS_EQUIPMENT = 4
    const val SWIMMING = 5
    const val TRAINING = 10
    const val WALKING = 11
    const val CROSS_COUNTRY_SKIING = 12
    const val ROWING = 15
    const val MOUNTAINEERING = 16
    const val HIKING = 17
    const val E_BIKING = 21
    const val HIIT = 62
    const val MEDITATION = 67
    const val MOBILITY = 86
}

/** Sport groups used by templates such as "two endurance sports". */
enum class SportGroup { ENDURANCE, STRENGTH, MOBILITY, GYMNASTICS, YOGA }

/**
 * Mapping of the product's validated FIT sport codes to challenge groups. There is no dedicated FIT code for
 * strength training in the product catalogue (TRAINING 10 is also used for band walks and is deliberately not
 * reinterpreted); therefore [SportGroup.STRENGTH] is intentionally empty and templates requiring it stay disabled
 * with an explicit capability reason instead of inventing a sport identity.
 */
object SportGroups {
    val endurance: Set<Int> = setOf(
        SportIds.RUNNING, SportIds.CYCLING, SportIds.SWIMMING, SportIds.WALKING, SportIds.HIKING,
        SportIds.CROSS_COUNTRY_SKIING, SportIds.ROWING, SportIds.MOUNTAINEERING, SportIds.E_BIKING,
    )
    val strength: Set<Int> = emptySet()
    val mobility: Set<Int> = setOf(SportIds.MOBILITY)

    fun sportsOf(group: SportGroup): Set<Int> = when (group) {
        SportGroup.ENDURANCE -> endurance
        SportGroup.STRENGTH -> strength
        SportGroup.MOBILITY -> mobility
        SportGroup.GYMNASTICS -> emptySet()
        SportGroup.YOGA -> emptySet()
    }

    fun groupOf(sportId: Int): SportGroup? = when (sportId) {
        in endurance -> SportGroup.ENDURANCE
        in strength -> SportGroup.STRENGTH
        in mobility -> SportGroup.MOBILITY
        else -> null
    }
}

enum class Difficulty { EASY, NORMAL, CHALLENGING }

/** Measurement capability a goal depends on. */
enum class MetricCapability {
    ACTIVITY_SESSION,
    ACTIVITY_DISTANCE,
    ACTIVITY_DURATION,
    /** Validated daily active-calorie counter (FIT 55/19); not FIT session total_calories. */
    ACTIVITY_CALORIES,
    DAILY_STEPS,
    SPORT_IDENTIFICATION,
}

/** Goal kinds. All goals of one rule are AND-combined; each goal has its own stable id. */
enum class GoalKind {
    /** Count of valid activities matching the sport filter. */
    ACTIVITY_COUNT,
    /** Sum of distance (metres) of valid activities matching the sport filter. */
    TOTAL_DISTANCE_METERS,
    /** Sum of duration (seconds) of valid activities matching the sport filter. */
    TOTAL_DURATION_SECONDS,
    /** Sum of active calories (kcal, explicitly activity calories, not total energy or a deficit). */
    ACTIVE_CALORIES_KCAL,
    /** Sum of daily step counters within the window. */
    STEPS,
    /** Number of different sports with at least one valid activity. */
    DISTINCT_SPORTS,
    /** Number of different local calendar days with at least one valid activity. */
    DISTINCT_ACTIVE_DAYS,
    /** At least [GoalSpec.target] sports, each with at least [GoalSpec.perSportMinActivities] valid activities. */
    SPORTS_WITH_MIN_ACTIVITIES,
    /** One single valid activity of [GoalSpec.singleActivityMetric] reaches [GoalSpec.target]. */
    SINGLE_ACTIVITY_THRESHOLD,
}

enum class SingleActivityMetric { DISTANCE_METERS, DURATION_SECONDS }

/** Declarative goal definition. [target] is positive and finite; meaning depends on [kind]. */
data class GoalSpec(
    val id: String,
    val kind: GoalKind,
    val target: Double,
    /** Empty means "any supported sport"; otherwise explicit FIT sport codes. */
    val sports: Set<Int> = emptySet(),
    /** Optional group filter combined with [sports]; a group without supported codes makes the goal unavailable. */
    val sportGroup: SportGroup? = null,
    val singleActivityMetric: SingleActivityMetric? = null,
    /** For [GoalKind.SPORTS_WITH_MIN_ACTIVITIES]: required activities per counted sport. */
    val perSportMinActivities: Int? = null,
    /** Per-activity minimums: only activities meeting every declared minimum count for this goal. */
    val minActivityDurationSeconds: Double? = null,
    val minActivityDistanceMeters: Double? = null,
    /**
     * G8.2 legacy field: per-activity minimum calories. Preserved losslessly for old stored rules only; newer
     * validated activity sources do not expose per-activity active calories, so such rules are non-evaluable.
     */
    val legacyMinActivityCaloriesKcal: Double? = null,
) {
    init {
        require(id.isNotBlank()) { "goal id must not be blank" }
        require(target.isFinite() && target > 0.0) { "goal target must be positive and finite" }
        require(minActivityDurationSeconds == null ||
            (minActivityDurationSeconds.isFinite() && minActivityDurationSeconds > 0.0)) {
            "minimum activity duration must be positive and finite"
        }
        require(minActivityDistanceMeters == null ||
            (minActivityDistanceMeters.isFinite() && minActivityDistanceMeters > 0.0)) {
            "minimum activity distance must be positive and finite"
        }
        require(legacyMinActivityCaloriesKcal == null ||
            (legacyMinActivityCaloriesKcal.isFinite() && legacyMinActivityCaloriesKcal > 0.0)) {
            "legacy minimum activity calories must be positive and finite"
        }
    }

    val hasMinimumRequirements: Boolean
        get() = minActivityDurationSeconds != null || minActivityDistanceMeters != null ||
            legacyMinActivityCaloriesKcal != null

    /** True when a sport passes the sport filter of this goal. */
    fun matchesSport(sportId: Int): Boolean {
        val groupOk = sportGroup?.let { sportId in SportGroups.sportsOf(it) } ?: true
        val explicitOk = sports.isEmpty() || sportId in sports
        return groupOk && explicitOk
    }
}

enum class PeriodKind { DAY, WEEKEND, WEEK, MONTH, QUARTER, YEAR, CUSTOM }

/**
 * Declarative period. Normal calendar periods are resolved against a local anchor date; CUSTOM stores an explicit
 * half-open local-date window ([customStartEpochDay], [customEndEpochDayExclusive]).
 */
data class PeriodSpec(
    val kind: PeriodKind,
    val customStartEpochDay: Long? = null,
    val customEndEpochDayExclusive: Long? = null,
) {
    companion object {
        fun custom(start: LocalDate, endExclusive: LocalDate) =
            PeriodSpec(PeriodKind.CUSTOM, start.toEpochDay(), endExclusive.toEpochDay())

        fun day() = PeriodSpec(PeriodKind.DAY)
        fun weekend() = PeriodSpec(PeriodKind.WEEKEND)
        fun week() = PeriodSpec(PeriodKind.WEEK)
        fun month() = PeriodSpec(PeriodKind.MONTH)
        fun quarter() = PeriodSpec(PeriodKind.QUARTER)
        fun year() = PeriodSpec(PeriodKind.YEAR)
    }
}

/** Resolved half-open local-date window [start, endExclusive). Boundaries are local dates in the user's zone. */
data class CalendarWindow(val start: LocalDate, val endExclusive: LocalDate) {
    init {
        require(endExclusive.isAfter(start)) { "window end must be after start" }
    }
    val days: Long get() = endExclusive.toEpochDay() - start.toEpochDay()
    operator fun contains(day: LocalDate): Boolean = !day.isBefore(start) && day.isBefore(endExclusive)
    fun containsEpochDay(epochDay: Long): Boolean = epochDay >= start.toEpochDay() && epochDay < endExclusive.toEpochDay()
    fun startMillis(zone: ZoneId): Long = start.atStartOfDay(zone).toInstant().toEpochMilli()
    fun endExclusiveMillis(zone: ZoneId): Long = endExclusive.atStartOfDay(zone).toInstant().toEpochMilli()
}

object CalendarWindows {
    /** Resolves [spec] against [anchor] in the local calendar (ISO weeks, Monday to Sunday; weekend Sat+Sun). */
    fun resolve(spec: PeriodSpec, anchor: LocalDate): CalendarWindow = when (spec.kind) {
        PeriodKind.DAY -> CalendarWindow(anchor, anchor.plusDays(1))
        PeriodKind.WEEKEND -> {
            val monday = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            CalendarWindow(monday.plusDays(5), monday.plusDays(7))
        }
        PeriodKind.WEEK -> {
            val monday = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            CalendarWindow(monday, monday.plusDays(7))
        }
        PeriodKind.MONTH -> {
            val first = anchor.withDayOfMonth(1)
            CalendarWindow(first, first.plusMonths(1))
        }
        PeriodKind.QUARTER -> {
            val month = ((anchor.monthValue - 1) / 3) * 3 + 1
            val first = LocalDate.of(anchor.year, month, 1)
            CalendarWindow(first, first.plusMonths(3))
        }
        PeriodKind.YEAR -> {
            val first = LocalDate.of(anchor.year, 1, 1)
            CalendarWindow(first, first.plusYears(1))
        }
        PeriodKind.CUSTOM -> {
            val start = spec.customStartEpochDay?.let(LocalDate::ofEpochDay)
            val end = spec.customEndEpochDayExclusive?.let(LocalDate::ofEpochDay)
            require(start != null && end != null) { "custom period needs explicit start and end" }
            CalendarWindow(start, end)
        }
    }

    /** Next consecutive window of the same period kind for recurrence (custom periods use their own day length). */
    fun next(spec: PeriodSpec, current: CalendarWindow): CalendarWindow = when (spec.kind) {
        PeriodKind.DAY -> CalendarWindow(current.endExclusive, current.endExclusive.plusDays(1))
        PeriodKind.WEEKEND -> CalendarWindow(current.endExclusive.plusDays(5), current.endExclusive.plusDays(7))
        PeriodKind.WEEK -> CalendarWindow(current.endExclusive, current.endExclusive.plusDays(7))
        PeriodKind.MONTH -> CalendarWindow(current.endExclusive, current.endExclusive.plusMonths(1))
        PeriodKind.QUARTER -> CalendarWindow(current.endExclusive, current.endExclusive.plusMonths(3))
        PeriodKind.YEAR -> CalendarWindow(current.endExclusive, current.endExclusive.plusYears(1))
        PeriodKind.CUSTOM -> CalendarWindow(current.endExclusive, current.endExclusive.plusDays(current.days))
    }
}

/** Recurrence is explicit and creates separate instances with their own frozen windows; old results never change. */
data class RepetitionSpec(val enabled: Boolean = false, val interval: PeriodKind? = null, val maxInstances: Int = 1) {
    init {
        if (enabled) {
            require(interval != null && interval != PeriodKind.CUSTOM) { "recurrence needs a calendar period" }
            require(maxInstances >= 1) { "maxInstances must be positive" }
        }
    }
}

enum class MedalTier { NONE, BRONZE, SILVER, GOLD }

/**
 * Explicit, fixed achievement tiers. Bronze requires completion of all goals (ratio 1.0); silver and gold require
 * completing every goal at their explicit ratio. Thresholds are shown before accepting and frozen in the snapshot;
 * they are achievement tiers for a personal challenge, never a placement against other people.
 */
data class MedalSpec(
    val bronzeRatio: Double = 1.0,
    /** Null when no higher measurable achievement exists for the challenge window (e.g. both weekend days). */
    val silverRatio: Double? = 1.25,
    val goldRatio: Double? = 1.5,
    /**
     * Legacy v1 rules allowed silver == bronze (1.0) and gold == silver. Those exact thresholds are preserved
     * losslessly for old stored rules only; current validation and feasibility use strict increasing tiers.
     */
    val legacyNonStrict: Boolean = false,
) {
    init {
        require(bronzeRatio == 1.0) { "bronze must mean completed challenge (ratio 1.0)" }
        if (legacyNonStrict) {
            require(silverRatio != null && silverRatio.isFinite() && silverRatio >= bronzeRatio) {
                "legacy silver medal ratio must be finite and at least bronze"
            }
            require(goldRatio != null && goldRatio.isFinite() && goldRatio >= silverRatio) {
                "legacy gold medal ratio must be finite and at least silver"
            }
        } else {
            require(silverRatio == null || (silverRatio.isFinite() && silverRatio > bronzeRatio)) {
                "silver medal ratio must be finite and strictly above bronze"
            }
            require(goldRatio == null || (goldRatio.isFinite() && silverRatio != null && goldRatio > silverRatio)) {
                "gold medal ratio must be finite and strictly above silver"
            }
        }
    }

    fun tierFor(achievementRatio: Double): MedalTier = when {
        !achievementRatio.isFinite() || achievementRatio < bronzeRatio - EPSILON -> MedalTier.NONE
        goldRatio != null && achievementRatio >= goldRatio - EPSILON -> MedalTier.GOLD
        silverRatio != null && achievementRatio >= silverRatio - EPSILON -> MedalTier.SILVER
        else -> MedalTier.BRONZE
    }

    companion object {
        private const val EPSILON = 1e-9
    }
}

/** Versioned, declarative challenge definition. */
data class ChallengeRule(
    val schemaVersion: Int = SCHEMA_VERSION,
    val ruleId: String,
    val templateId: String? = null,
    val catalogNumber: Int? = null,
    val category: String,
    val title: String,
    val description: String,
    val period: PeriodSpec,
    val goals: List<GoalSpec>,
    val medals: MedalSpec = MedalSpec(),
    val difficulty: Difficulty = Difficulty.NORMAL,
    val repetition: RepetitionSpec = RepetitionSpec(),
    /**
     * Non-empty only for stored legacy rules that were valid in an older schema but cannot be evaluated reliably
     * with the current validated data semantics (e.g. sport-filtered active calories or legacy minimum calories).
     * Such rules are preserved verbatim and never treated as success or failure.
     */
    val unavailableReasons: List<String> = emptyList(),
) {
    val isEvaluable: Boolean get() = unavailableReasons.isEmpty()

    companion object {
        const val SCHEMA_VERSION = 2
        private val ID_PATTERN = Regex("[a-z0-9][a-z0-9._@-]{0,95}")
        fun isValidId(id: String): Boolean = ID_PATTERN.matches(id)
    }
}

data class CapabilityStatus(
    val supported: Boolean,
    val reasons: List<String> = emptyList(),
) {
    companion object {
        val SUPPORTED = CapabilityStatus(true)
    }
}

class ChallengeRuleValidator(private val capabilities: CapabilityCatalog = CapabilityCatalog.PRODUCTION) {
    /** Structural validation, independent of current data capabilities. Returns human-readable technical errors. */
    fun validate(rule: ChallengeRule): List<String> = buildList {
        if (rule.schemaVersion != ChallengeRule.SCHEMA_VERSION) add("unsupported schemaVersion ${rule.schemaVersion}")
        if (rule.medals.legacyNonStrict) add("legacy non-strict medal ratios require legacy evaluation and are not supported")
        if (!ChallengeRule.isValidId(rule.ruleId)) add("invalid ruleId '${rule.ruleId}'")
        if (rule.title.isBlank()) add("title must not be blank")
        if (rule.category.isBlank()) add("category must not be blank")
        validatePeriod(rule.period)?.let(::add)
        if (rule.goals.isEmpty()) add("challenge needs at least one goal")
        val ids = HashSet<String>()
        rule.goals.forEachIndexed { index, goal ->
            if (!ids.add(goal.id)) add("duplicate goal id '${goal.id}'")
            validateGoal(goal, index)?.let(::add)
        }
        if (rule.repetition.enabled && rule.period.kind == PeriodKind.CUSTOM) add("custom period cannot recur automatically")
    }

    fun capability(rule: ChallengeRule): CapabilityStatus {
        val reasons = LinkedHashSet<String>()
        rule.goals.forEach { goal ->
            if (goal.minActivityDistanceMeters != null) requireCapability(MetricCapability.ACTIVITY_DISTANCE, reasons)
            if (goal.minActivityDurationSeconds != null) requireCapability(MetricCapability.ACTIVITY_DURATION, reasons)
            when (goal.kind) {
                GoalKind.ACTIVITY_COUNT -> {
                    requireCapability(MetricCapability.ACTIVITY_SESSION, reasons)
                    requireSports(goal, reasons)
                }
                GoalKind.TOTAL_DISTANCE_METERS -> {
                    requireCapability(MetricCapability.ACTIVITY_DISTANCE, reasons)
                    requireSports(goal, reasons)
                }
                GoalKind.TOTAL_DURATION_SECONDS -> {
                    requireCapability(MetricCapability.ACTIVITY_DURATION, reasons)
                    requireSports(goal, reasons)
                }
                GoalKind.ACTIVE_CALORIES_KCAL -> requireCapability(MetricCapability.ACTIVITY_CALORIES, reasons)
                GoalKind.STEPS -> requireCapability(MetricCapability.DAILY_STEPS, reasons)
                GoalKind.DISTINCT_SPORTS -> {
                    requireCapability(MetricCapability.ACTIVITY_SESSION, reasons)
                    requireCapability(MetricCapability.SPORT_IDENTIFICATION, reasons)
                    requireSports(goal, reasons)
                }
                GoalKind.DISTINCT_ACTIVE_DAYS -> {
                    requireCapability(MetricCapability.ACTIVITY_SESSION, reasons)
                    requireSports(goal, reasons)
                }
                GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> {
                    requireCapability(MetricCapability.ACTIVITY_SESSION, reasons)
                    requireCapability(MetricCapability.SPORT_IDENTIFICATION, reasons)
                    requireSports(goal, reasons)
                }
                GoalKind.SINGLE_ACTIVITY_THRESHOLD -> {
                    val metric = goal.singleActivityMetric ?: SingleActivityMetric.DISTANCE_METERS
                    requireCapability(
                        if (metric == SingleActivityMetric.DISTANCE_METERS) MetricCapability.ACTIVITY_DISTANCE
                        else MetricCapability.ACTIVITY_DURATION,
                        reasons,
                    )
                    requireSports(goal, reasons)
                }
            }
        }
        return if (reasons.isEmpty()) CapabilityStatus.SUPPORTED else CapabilityStatus(false, reasons.toList())
    }

    private fun requireSports(goal: GoalSpec, reasons: MutableSet<String>) {
        if (goal.sportGroup != null && SportGroups.sportsOf(goal.sportGroup).isEmpty()) {
            reasons += "unsupported sport group ${goal.sportGroup.name}: no validated sport mapping"
        }
        val unsupported = goal.sports.filter { it !in capabilities.supportedSports }
        if (unsupported.isNotEmpty()) {
            reasons += "unsupported sports ${unsupported.sorted().joinToString(",")}"
        }
        if (goal.sports.isEmpty() && goal.sportGroup == null &&
            goal.kind in setOf(GoalKind.ACTIVITY_COUNT, GoalKind.DISTINCT_SPORTS, GoalKind.SPORTS_WITH_MIN_ACTIVITIES) &&
            capabilities.supportedSports.isEmpty()
        ) {
            reasons += "no supported sports"
        }
    }

    private fun requireCapability(capability: MetricCapability, reasons: MutableSet<String>) {
        if (capability !in capabilities.supportedMetrics) {
            reasons += "unsupported metric ${capability.name}: ${capabilities.reasonFor(capability)}"
        }
    }

    private fun validatePeriod(period: PeriodSpec): String? = when (period.kind) {
        PeriodKind.CUSTOM -> {
            val start = period.customStartEpochDay
            val end = period.customEndEpochDayExclusive
            if (start == null || end == null) "custom period needs start and end"
            else if (end <= start) "custom period end must be after start"
            else if (end - start > MAX_PERIOD_DAYS) "custom period exceeds $MAX_PERIOD_DAYS days"
            else null
        }
        else -> if (period.customStartEpochDay != null || period.customEndEpochDayExclusive != null) {
            "calendar period must not carry custom bounds"
        } else null
    }

    private fun validateGoal(goal: GoalSpec, index: Int): String? {
        val prefix = "goal[$index]"
        if (!ChallengeRule.isValidId(goal.id)) return "$prefix invalid id '${goal.id}'"
        if (goal.sports.any { it < 0 }) return "$prefix negative sport code"
        if (goal.legacyMinActivityCaloriesKcal != null) {
            return "$prefix legacy per-activity minimum calories cannot be evaluated from the validated activity source"
        }
        return when (goal.kind) {
            GoalKind.ACTIVITY_COUNT, GoalKind.DISTINCT_SPORTS, GoalKind.DISTINCT_ACTIVE_DAYS -> when {
                !isWhole(goal.target) || goal.target < 1.0 -> "$prefix target must be a positive integer"
                goal.singleActivityMetric != null -> "$prefix singleActivityMetric is only valid for SINGLE_ACTIVITY_THRESHOLD"
                else -> null
            }
            GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> when {
                !isWhole(goal.target) || goal.target < 1.0 -> "$prefix target must be a positive integer"
                (goal.perSportMinActivities ?: 0) < 1 -> "$prefix perSportMinActivities must be positive"
                goal.singleActivityMetric != null -> "$prefix singleActivityMetric is only valid for SINGLE_ACTIVITY_THRESHOLD"
                else -> null
            }
            GoalKind.TOTAL_DISTANCE_METERS, GoalKind.TOTAL_DURATION_SECONDS -> when {
                goal.perSportMinActivities != null -> "$prefix perSportMinActivities is only valid for SPORTS_WITH_MIN_ACTIVITIES"
                goal.singleActivityMetric != null -> "$prefix singleActivityMetric is only valid for SINGLE_ACTIVITY_THRESHOLD"
                else -> null
            }
            GoalKind.ACTIVE_CALORIES_KCAL -> when {
                goal.sports.isNotEmpty() || goal.sportGroup != null ->
                    "$prefix active calories use the validated daily counter and cannot filter sports"
                goal.perSportMinActivities != null -> "$prefix perSportMinActivities is only valid for SPORTS_WITH_MIN_ACTIVITIES"
                goal.singleActivityMetric != null -> "$prefix singleActivityMetric is only valid for SINGLE_ACTIVITY_THRESHOLD"
                goal.hasMinimumRequirements -> "$prefix per-activity minimums are not valid for daily active calories"
                else -> null
            }
            GoalKind.STEPS -> when {
                goal.perSportMinActivities != null -> "$prefix perSportMinActivities is only valid for SPORTS_WITH_MIN_ACTIVITIES"
                goal.singleActivityMetric != null -> "$prefix singleActivityMetric is only valid for SINGLE_ACTIVITY_THRESHOLD"
                goal.hasMinimumRequirements -> "$prefix per-activity minimum requirements are not valid for STEPS"
                else -> null
            }
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> when {
                goal.singleActivityMetric == null -> "$prefix singleActivityMetric is required"
                goal.perSportMinActivities != null -> "$prefix perSportMinActivities not allowed"
                else -> null
            }
        }
    }

    private fun isWhole(value: Double): Boolean = value.isFinite() && value == kotlin.math.floor(value)

    private companion object {
        const val MAX_PERIOD_DAYS = 3_660L // ten years
    }
}

/**
 * Capability catalogue of the product: only metrics and sports with an existing validated data path are offered.
 * Unsupported templates stay in the catalogue with an explicit reason and are never selectable or evaluated as
 * success.
 */
data class CapabilityCatalog(
    val supportedSports: Set<Int>,
    val supportedMetrics: Set<MetricCapability>,
    val metricReasons: Map<MetricCapability, String> = emptyMap(),
) {
    fun reasonFor(capability: MetricCapability): String =
        metricReasons[capability] ?: if (capability in supportedMetrics) "available" else "not available in the current data source"

    companion object {
        val SUPPORTED_SPORTS: Set<Int> = setOf(
            SportIds.RUNNING, SportIds.CYCLING, SportIds.SWIMMING, SportIds.WALKING, SportIds.HIKING,
            SportIds.CROSS_COUNTRY_SKIING, SportIds.ROWING, SportIds.MOUNTAINEERING, SportIds.E_BIKING,
            SportIds.MOBILITY, SportIds.MEDITATION,
        )
        val SUPPORTED_METRICS: Set<MetricCapability> = setOf(
            MetricCapability.ACTIVITY_SESSION,
            MetricCapability.ACTIVITY_DISTANCE,
            MetricCapability.ACTIVITY_DURATION,
            MetricCapability.ACTIVITY_CALORIES,
            MetricCapability.DAILY_STEPS,
            MetricCapability.SPORT_IDENTIFICATION,
        )
        val PRODUCTION = CapabilityCatalog(
            supportedSports = SUPPORTED_SPORTS,
            supportedMetrics = SUPPORTED_METRICS,
        )
    }
}

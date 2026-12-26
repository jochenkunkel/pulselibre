package de.pulselibre.gamification

import kotlin.math.ceil
import kotlin.math.floor

/**
 * Declarative feasibility checks for medal thresholds (#1381 G8.2). These are technical/calendar capacity bounds,
 * not medical or training recommendations: window days, available validated sport identifiers, and conservative
 * per-day upper bounds already used by the product. Rounding and discrete capacities are checked exactly.
 */
object ChallengeFeasibility {
    const val MAX_STEPS_PER_DAY = 100_000.0
    const val MAX_ACTIVE_CALORIES_PER_DAY = 20_000.0
    const val MAX_SECONDS_PER_DAY = 86_400.0
    /** Generous technical sanity bound for distance feasibility; far above all catalogue/ generated targets. */
    const val MAX_DISTANCE_METERS_PER_DAY = 1_000_000.0
    /** Technical bound for distinct counted sessions per local day (supports multiple recorded activities). */
    const val MAX_ACTIVITIES_PER_DAY = 10L

    data class Report(
        val thresholdIssues: List<String>,
        val capabilityReasons: List<String>,
    ) {
        val thresholdsFeasible: Boolean get() = thresholdIssues.isEmpty()
    }

    internal sealed interface Capacity {
        data class Discrete(val maxUnits: Long) : Capacity
        data class Continuous(val maxAmount: Double) : Capacity
        data object Unavailable : Capacity
    }

    /** Minimum calendar days of a period kind (leap-year and February safe); null for an explicit custom window. */
    fun minimumWindowDays(period: PeriodKind): Int? = when (period) {
        PeriodKind.DAY -> 1
        PeriodKind.WEEKEND -> 2
        PeriodKind.WEEK -> 7
        PeriodKind.MONTH -> 28
        PeriodKind.QUARTER -> 90
        PeriodKind.YEAR -> 365
        PeriodKind.CUSTOM -> null
    }

    /** Exact window length for an explicit custom period, otherwise the minimum calendar length. */
    fun windowDays(period: PeriodSpec): Int =
        if (period.kind == PeriodKind.CUSTOM) {
            val start = period.customStartEpochDay
            val end = period.customEndEpochDayExclusive
            if (start != null && end != null && end > start && end - start <= Int.MAX_VALUE) (end - start).toInt() else 30
        } else minimumWindowDays(period.kind) ?: 30

    fun check(
        rule: ChallengeRule,
        windowDays: Int,
        capabilities: CapabilityCatalog = CapabilityCatalog.PRODUCTION,
        validator: ChallengeRuleValidator = ChallengeRuleValidator(capabilities),
    ): Report {
        val issues = ArrayList<String>()
        if (windowDays < 1) issues += "window has no days"
        validator.validate(rule).forEach { issues += "invalid rule: $it" }
        val capability = validator.capability(rule)
        val capacities = rule.goals.map { capacity(it, windowDays.coerceAtLeast(0), capabilities) }
        val allAvailable = capacities.none { it is Capacity.Unavailable }

        rule.goals.forEachIndexed { index, goal ->
            val label = "goal ${goal.id} (${goal.kind})"
            goal.minActivityDurationSeconds?.let {
                if (!it.isFinite() || it <= 0.0 || it > windowDays.coerceAtLeast(0) * MAX_SECONDS_PER_DAY + EPSILON) {
                    issues += "$label minimum activity duration exceeds window capacity"
                }
            }
            goal.minActivityDistanceMeters?.let {
                if (!it.isFinite() || it <= 0.0 || it > windowDays.coerceAtLeast(0) * MAX_DISTANCE_METERS_PER_DAY + EPSILON) {
                    issues += "$label minimum activity distance exceeds window capacity"
                }
            }
            goal.minActivityCaloriesKcal?.let {
                if (!it.isFinite() || it <= 0.0 || it > windowDays.coerceAtLeast(0) * MAX_ACTIVE_CALORIES_PER_DAY + EPSILON) {
                    issues += "$label minimum activity calories exceed window capacity"
                }
            }
            val cap = capacities[index]
            if (cap is Capacity.Unavailable) return@forEachIndexed
            if (!canReach(goal, cap, 1.0)) issues += "$label bronze target is not reachable in $windowDays days"
            val tiers = buildList {
                add(MedalTier.BRONZE to rule.medals.bronzeRatio)
                rule.medals.silverRatio?.let { add(MedalTier.SILVER to it) }
                rule.medals.goldRatio?.let { add(MedalTier.GOLD to it) }
            }
            for ((tier, ratio) in tiers) {
                if (!ratio.isFinite() || ratio <= 0.0) {
                    issues += "$label ${tier.name} threshold is not positive"
                    continue
                }
                if (!canReach(goal, cap, ratio)) {
                    issues += "$label ${tier.name} requires ${requiredAmount(goal, cap, ratio)} but capacity is ${capacityLabel(cap)}"
                }
                if (goal.kind == GoalKind.SPORTS_WITH_MIN_ACTIVITIES && cap is Capacity.Discrete) {
                    val needed = ceil(ratio * goal.target - EPSILON).toLong()
                    val totalActivities = needed * (goal.perSportMinActivities ?: 1).toLong()
                    val maxActivities = windowDays.coerceAtLeast(0) * MAX_ACTIVITIES_PER_DAY
                    if (needed > cap.maxUnits || totalActivities > maxActivities) {
                        issues += "$label ${tier.name} requires $totalActivities activities in $windowDays days"
                    }
                }
            }
        }

        if (allAvailable && rule.goals.isNotEmpty() && windowDays >= 1) {
            val medals = rule.medals
            val silver = medals.silverRatio
            val gold = medals.goldRatio
            if (silver != null && gold != null &&
                rule.goals.indices.all { canReach(rule.goals[it], capacities[it], silver) } &&
                rule.goals.indices.all { canReach(rule.goals[it], capacities[it], gold) }
            ) {
                val minAtSilver = rule.goals.indices.minOf { index ->
                    minRatioAtOrAbove(rule.goals[index], capacities[index], silver)
                }
                if (minAtSilver >= gold - EPSILON) {
                    issues += "silver tier is shadowed: every silver achievement already reaches gold"
                }
            }
        }
        return Report(issues, capability.reasons)
    }

    internal fun capacity(
        goal: GoalSpec,
        windowDays: Int,
        capabilities: CapabilityCatalog,
    ): Capacity {
        if (windowDays < 1) return Capacity.Discrete(0)
        return when (goal.kind) {
            GoalKind.STEPS -> Capacity.Continuous(windowDays * MAX_STEPS_PER_DAY)
            GoalKind.ACTIVE_CALORIES_KCAL -> if (sportsReachable(goal, capabilities)) {
                Capacity.Continuous(windowDays * MAX_ACTIVE_CALORIES_PER_DAY)
            } else Capacity.Unavailable
            GoalKind.TOTAL_DISTANCE_METERS -> if (sportsReachable(goal, capabilities)) {
                Capacity.Continuous(windowDays * MAX_DISTANCE_METERS_PER_DAY)
            } else Capacity.Unavailable
            GoalKind.TOTAL_DURATION_SECONDS -> if (sportsReachable(goal, capabilities)) {
                Capacity.Continuous(windowDays * MAX_SECONDS_PER_DAY)
            } else Capacity.Unavailable
            GoalKind.DISTINCT_ACTIVE_DAYS -> if (sportsReachable(goal, capabilities)) {
                Capacity.Discrete(windowDays.toLong())
            } else Capacity.Unavailable
            GoalKind.ACTIVITY_COUNT -> if (sportsReachable(goal, capabilities)) {
                Capacity.Discrete(windowDays * MAX_ACTIVITIES_PER_DAY)
            } else Capacity.Unavailable
            GoalKind.DISTINCT_SPORTS, GoalKind.SPORTS_WITH_MIN_ACTIVITIES ->
                availableSports(goal, capabilities)?.let { Capacity.Discrete(it.toLong()) } ?: Capacity.Unavailable
            GoalKind.SINGLE_ACTIVITY_THRESHOLD -> if (sportsReachable(goal, capabilities)) {
                when (goal.singleActivityMetric ?: SingleActivityMetric.DISTANCE_METERS) {
                    SingleActivityMetric.DISTANCE_METERS ->
                        Capacity.Continuous(windowDays * MAX_DISTANCE_METERS_PER_DAY)
                    SingleActivityMetric.DURATION_SECONDS ->
                        Capacity.Continuous(windowDays * MAX_SECONDS_PER_DAY)
                }
            } else Capacity.Unavailable
        }
    }

    private fun sportsReachable(goal: GoalSpec, capabilities: CapabilityCatalog): Boolean {
        val groupSports = goal.sportGroup?.let { SportGroups.sportsOf(it) }
        if (groupSports != null && groupSports.isEmpty()) return false
        val base = groupSports ?: capabilities.supportedSports
        val supported = base intersect capabilities.supportedSports
        if (supported.isEmpty()) return false
        return goal.sports.isEmpty() || (goal.sports intersect supported).isNotEmpty()
    }

    internal fun availableSports(goal: GoalSpec, capabilities: CapabilityCatalog): Int? {
        val groupSports = goal.sportGroup?.let { SportGroups.sportsOf(it) }
        if (groupSports != null && groupSports.isEmpty()) return null
        val base = groupSports ?: capabilities.supportedSports
        val supported = base intersect capabilities.supportedSports
        if (supported.isEmpty()) return null
        return if (goal.sports.isEmpty()) supported.size else (supported intersect goal.sports).size.takeIf { it > 0 }
    }

    private fun canReach(goal: GoalSpec, capacity: Capacity, ratio: Double): Boolean =
        when (capacity) {
            Capacity.Unavailable -> false
            is Capacity.Discrete -> {
                val needed = ceil(ratio * goal.target - EPSILON).toLong()
                needed in 1..capacity.maxUnits
            }
            is Capacity.Continuous -> ratio * goal.target <= capacity.maxAmount + EPSILON
        }

    private fun minRatioAtOrAbove(goal: GoalSpec, capacity: Capacity, ratio: Double): Double =
        when (capacity) {
            is Capacity.Discrete -> ceil(ratio * goal.target - EPSILON) / goal.target
            is Capacity.Continuous -> ratio
            Capacity.Unavailable -> Double.POSITIVE_INFINITY
        }

    private fun requiredAmount(goal: GoalSpec, capacity: Capacity, ratio: Double): String =
        when (capacity) {
            is Capacity.Discrete -> "${ceil(ratio * goal.target - EPSILON).toLong()} units"
            is Capacity.Continuous -> "${ratio * goal.target} units"
            Capacity.Unavailable -> "unavailable"
        }

    private fun capacityLabel(capacity: Capacity): String =
        when (capacity) {
            is Capacity.Discrete -> "${capacity.maxUnits} units"
            is Capacity.Continuous -> "${capacity.maxAmount} units"
            Capacity.Unavailable -> "unavailable"
        }

    private const val EPSILON = 1e-9
}

/**
 * Deterministic medal-threshold policy for new rules (#1381 G8.2): keeps the default 1.25/1.5 overachievement
 * when every tier is achievable and each tier can actually be awarded within the window/catalog capacity;
 * otherwise raises the gold threshold above the next discrete achievement or omits tiers that cannot exist.
 */
object ChallengeMedalPolicy {
    const val DEFAULT_SILVER = 1.25
    const val DEFAULT_GOLD = 1.5

    fun feasibleMedals(
        goals: List<GoalSpec>,
        windowDays: Int,
        capabilities: CapabilityCatalog = CapabilityCatalog.PRODUCTION,
    ): MedalSpec {
        if (goals.isEmpty() || windowDays < 1) return MedalSpec(1.0, null, null)
        val capacities = goals.map { ChallengeFeasibility.capacity(it, windowDays, capabilities) }
        if (capacities.any { it is ChallengeFeasibility.Capacity.Unavailable }) return MedalSpec(1.0, null, null)

        fun canReachAll(ratio: Double): Boolean = goals.indices.all { index ->
            when (val capacity = capacities[index]) {
                is ChallengeFeasibility.Capacity.Discrete -> {
                    val needed = ceil(ratio * goals[index].target - EPSILON).toLong()
                    needed in 1..capacity.maxUnits
                }
                is ChallengeFeasibility.Capacity.Continuous ->
                    ratio * goals[index].target <= capacity.maxAmount + EPSILON
                ChallengeFeasibility.Capacity.Unavailable -> false
            }
        }

        if (!canReachAll(1.0)) return MedalSpec(1.0, null, null)
        val silver = DEFAULT_SILVER
        if (!canReachAll(silver)) return MedalSpec(1.0, null, null)
        val defaultGold = DEFAULT_GOLD
        if (!canReachAll(defaultGold)) return MedalSpec(1.0, silver, null)

        val minAtSilver = goals.indices.minOf { index ->
            when (val capacity = capacities[index]) {
                is ChallengeFeasibility.Capacity.Discrete ->
                    ceil(silver * goals[index].target - EPSILON) / goals[index].target
                is ChallengeFeasibility.Capacity.Continuous -> silver
                ChallengeFeasibility.Capacity.Unavailable -> Double.POSITIVE_INFINITY
            }
        }
        if (minAtSilver < defaultGold - EPSILON) return MedalSpec(1.0, silver, defaultGold)

        // Default gold would make silver unreachable because discrete counts jump straight to the gold ratio.
        // Pick the smallest next achievable discrete ratio above the silver counts that every goal can reach.
        val nextRatios = goals.indices.mapNotNull { index ->
            val capacity = capacities[index] as? ChallengeFeasibility.Capacity.Discrete ?: return@mapNotNull null
            val target = goals[index].target
            val nextCount = floor(minAtSilver * target + COUNT_EPSILON).toLong() + 1L
            if (nextCount in 1..capacity.maxUnits) nextCount.toDouble() / target else null
        }
        if (nextRatios.isEmpty()) return MedalSpec(1.0, silver, null)
        val candidate = nextRatios.min()
        if (candidate > minAtSilver + EPSILON && canReachAll(candidate)) {
            return MedalSpec(1.0, silver, candidate)
        }
        return MedalSpec(1.0, silver, null)
    }

    private const val EPSILON = 1e-9
    private const val COUNT_EPSILON = 1e-7
}

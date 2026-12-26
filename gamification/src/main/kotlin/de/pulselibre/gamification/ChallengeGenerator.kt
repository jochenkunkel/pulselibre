package de.pulselibre.gamification

import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

/** Input of the deterministic offline generator. No clock, network or external model is consulted. */
data class GeneratorRequest(
    val seed: Long,
    val count: Int = 10,
    val period: PeriodKind? = null,
    val difficulty: Difficulty? = null,
    /** Already known rule ids and content fingerprints (e.g. catalogue + personal rules) that must not repeat. */
    val existingFingerprints: Set<String> = emptySet(),
    val existingRuleIds: Set<String> = emptySet(),
) {
    init {
        require(count in 1..MAX_COUNT) { "count must be between 1 and $MAX_COUNT" }
    }

    companion object {
        const val MAX_COUNT = 100
    }
}

/**
 * Rule-based generator for further valid challenge variants. It only combines validated sports, metrics,
 * periods and realistic target ranges; unsupported metrics/sports are never generated. Every result has a stable
 * content-derived identifier and a deterministic content fingerprint.
 */
class ChallengeGenerator(
    private val capabilities: CapabilityCatalog = CapabilityCatalog.PRODUCTION,
    private val validator: ChallengeRuleValidator = ChallengeRuleValidator(capabilities),
) {
    private data class SportProfile(
        val sportId: Int,
        val name: String,
        val unit: String,
        val minPerDay: Double,
        val maxPerDay: Double,
    )

    private val profiles: List<SportProfile> = listOf(
        SportProfile(SportIds.RUNNING, "Laufen", "km", 1.0, 6.0),
        SportProfile(SportIds.CYCLING, "Fahrrad", "km", 5.0, 25.0),
        SportProfile(SportIds.HIKING, "Wandern", "km", 2.0, 10.0),
        SportProfile(SportIds.SWIMMING, "Schwimmen", "km", 0.3, 1.5),
        SportProfile(SportIds.WALKING, "Gehen", "km", 2.0, 8.0),
        SportProfile(SportIds.ROWING, "Rudern", "km", 1.0, 6.0),
        SportProfile(SportIds.E_BIKING, "E-Bike", "km", 8.0, 35.0),
    ).filter { it.sportId in capabilities.supportedSports }

    fun generate(request: GeneratorRequest): List<ChallengeRule> {
        if (profiles.isEmpty()) return emptyList()
        val random = Random(request.seed)
        val result = ArrayList<ChallengeRule>(request.count)
        val known = request.existingFingerprints.toMutableSet()
        val knownIds = request.existingRuleIds.toMutableSet()
        val maxAttempts = request.count * MAX_ATTEMPTS_FACTOR
        var attempts = 0
        while (result.size < request.count && attempts < maxAttempts) {
            attempts++
            val candidate = buildCandidate(random, request)
            if (validator.validate(candidate).isNotEmpty()) continue
            if (!validator.capability(candidate).supported) continue
            val windowDays = ChallengeFeasibility.minimumWindowDays(candidate.period.kind) ?: daysFor(candidate.period.kind)
            if (!plausibleTargets(candidate, windowDays)) continue
            if (ChallengeFeasibility.check(candidate, windowDays, capabilities).thresholdIssues.isNotEmpty()) continue
            val fingerprint = fingerprint(candidate)
            if (!known.add(fingerprint)) continue
            if (!knownIds.add(candidate.ruleId)) continue
            result += candidate
        }
        return result
    }


    /**
     * Technical plausibility guard for generated suggestions (not a training recommendation): per-window caps keep
     * random combinations within the declared sport/day profiles even if a future template branch widens ranges.
     */
    private fun plausibleTargets(rule: ChallengeRule, windowDays: Int): Boolean {
        val maxDuration = windowDays.toDouble() * 8.0 * 3600.0 // at most 8 h of declared target activity per day
        val maxDistance = windowDays.toDouble() * 100_000.0   // 100 km per day technical bound
        val maxSteps = minOf(1_500_000.0, windowDays.toDouble() * 30_000.0)
        val maxCalories = minOf(60_000.0, windowDays.toDouble() * 2_500.0)
        return rule.goals.all { g ->
            val targetOk = when (g.kind) {
                GoalKind.STEPS -> g.target in 5_000.0..maxSteps
                GoalKind.ACTIVE_CALORIES_KCAL -> g.target in 300.0..maxCalories
                GoalKind.TOTAL_DURATION_SECONDS -> g.target in 300.0..maxDuration
                GoalKind.TOTAL_DISTANCE_METERS -> g.target in 1_000.0..maxDistance
                GoalKind.ACTIVITY_COUNT -> g.target in 1.0..(windowDays.toLong() * 10L).coerceAtMost(365L).toDouble()
                GoalKind.SINGLE_ACTIVITY_THRESHOLD -> when (g.singleActivityMetric ?: SingleActivityMetric.DISTANCE_METERS) {
                    SingleActivityMetric.DISTANCE_METERS -> g.target in 100.0..100_000.0
                    SingleActivityMetric.DURATION_SECONDS -> g.target in 300.0..28_800.0
                }
                else -> true
            }
            val minDurationOk = g.minActivityDurationSeconds?.let { it <= maxOf(g.target, 28_800.0) && it <= maxDuration } ?: true
            val minDistanceOk = g.minActivityDistanceMeters?.let { it <= maxOf(g.target, 100_000.0) && it <= maxDistance } ?: true
            targetOk && minDurationOk && minDistanceOk
        }
    }

    private fun buildCandidate(random: Random, request: GeneratorRequest): ChallengeRule {
        val difficulty = request.difficulty ?: Difficulty.entries[random.nextInt(Difficulty.entries.size)]
        val period = request.period ?: PERIODS[random.nextInt(PERIODS.size)]
        val days = daysFor(period)
        val difficultyFactor = when (difficulty) {
            Difficulty.EASY -> 0.7
            Difficulty.NORMAL -> 1.0
            Difficulty.CHALLENGING -> 1.45
        }
        val goals = when (random.nextInt(6)) {
            0, 1 -> singleSportDistanceOrDuration(random, period, days, difficultyFactor)
            2 -> singleSportCount(random, period, days, difficultyFactor)
            3 -> stepsGoal(random, period, days, difficultyFactor)
            4 -> activeCaloriesGoal(random, period, days, difficultyFactor)
            else -> combinedGoals(random, period, days, difficultyFactor)
        }
        val title = titleFor(goals, period)
        val base = ChallengeRule(
            schemaVersion = ChallengeRule.SCHEMA_VERSION,
            ruleId = "pending",
            templateId = null,
            catalogNumber = null,
            category = "Vorschlag",
            title = title,
            description = "$title (frei generierte, offline berechnete Vorlage)",
            period = when (period) {
                PeriodKind.DAY -> PeriodSpec.day()
                PeriodKind.WEEKEND -> PeriodSpec.weekend()
                PeriodKind.WEEK -> PeriodSpec.week()
                PeriodKind.MONTH -> PeriodSpec.month()
                PeriodKind.QUARTER -> PeriodSpec.quarter()
                PeriodKind.YEAR -> PeriodSpec.year()
                PeriodKind.CUSTOM -> PeriodSpec.custom(java.time.LocalDate.of(2026, 1, 1), java.time.LocalDate.of(2026, 2, 1))
            },
            goals = goals,
            // Explicit, window-feasible achievement tiers: bronze = all goals; higher tiers only when achievable.
            medals = ChallengeMedalPolicy.feasibleMedals(
                goals = goals,
                windowDays = ChallengeFeasibility.minimumWindowDays(period) ?: daysFor(period),
                capabilities = capabilities,
            ),
            difficulty = difficulty,
        )
        val id = stableId(base)
        return base.copy(ruleId = id)
    }

    private fun singleSportDistanceOrDuration(
        random: Random, period: PeriodKind, days: Int, factor: Double,
    ): List<GoalSpec> {
        val profile = profiles.random(random)
        return when {
            MetricCapability.ACTIVITY_DISTANCE in capabilities.supportedMetrics && random.nextInt(3) == 0 -> {
                val rawKm = profile.minPerDay + (profile.maxPerDay - profile.minPerDay) * random.nextDouble()
                val km = roundTarget(rawKm, 0.5).coerceAtLeast(0.5)
                val minDuration = if (MetricCapability.ACTIVITY_DURATION in capabilities.supportedMetrics && random.nextBoolean()) {
                    roundTarget(15.0 + 45.0 * random.nextDouble(), 5.0) * 60.0
                } else null
                listOf(
                    GoalSpec("single_activity", GoalKind.SINGLE_ACTIVITY_THRESHOLD, km * 1000.0,
                        sports = setOf(profile.sportId), singleActivityMetric = SingleActivityMetric.DISTANCE_METERS,
                        minActivityDurationSeconds = minDuration),
                )
            }
            MetricCapability.ACTIVITY_DISTANCE in capabilities.supportedMetrics && random.nextBoolean() -> {
                val raw = profile.minPerDay + (profile.maxPerDay - profile.minPerDay) * random.nextDouble()
                val km = roundTarget(raw * days * factor, 0.5)
                val minKm = if (random.nextBoolean()) {
                    roundTarget(minOf(km, max(profile.minPerDay, km * (0.15 + 0.15 * random.nextDouble()))), 0.5)
                } else null
                listOf(
                    GoalSpec("distance", GoalKind.TOTAL_DISTANCE_METERS, km * 1000.0, sports = setOf(profile.sportId),
                        minActivityDistanceMeters = minKm?.times(1000.0)),
                )
            }
            MetricCapability.ACTIVITY_DURATION in capabilities.supportedMetrics -> {
                val raw = (300.0 + 2400.0 * random.nextDouble()) * (days / 7.0) * factor
                val minutes = roundTarget(raw / 60.0, 5.0).coerceAtLeast(15.0)
                val minMinutes = if (random.nextBoolean()) {
                    roundTarget(minOf(minutes, max(10.0, minutes * (0.2 + 0.2 * random.nextDouble()))), 5.0)
                } else null
                listOf(
                    GoalSpec("duration", GoalKind.TOTAL_DURATION_SECONDS, minutes * 60.0, sports = setOf(profile.sportId),
                        minActivityDurationSeconds = minMinutes?.times(60.0)),
                )
            }
            else -> singleSportCount(random, period, days, factor, profile)
        }
    }

    private fun singleSportCount(
        random: Random,
        period: PeriodKind,
        days: Int,
        factor: Double,
        chosenProfile: SportProfile? = null,
    ): List<GoalSpec> {
        val profile = chosenProfile ?: profiles.random(random)
        val target = countTarget(period, days, factor, random).toDouble()
        val min = activityMinimum(profile, random)
        return listOf(
            GoalSpec("sessions", GoalKind.ACTIVITY_COUNT, target, sports = setOf(profile.sportId),
                minActivityDistanceMeters = min.first, minActivityDurationSeconds = min.second),
        )
    }

    /** Realistic optional minimum per counted activity from the same validated sport profile. */
    private fun activityMinimum(profile: SportProfile, random: Random): Pair<Double?, Double?> = when {
        MetricCapability.ACTIVITY_DISTANCE in capabilities.supportedMetrics && random.nextBoolean() -> {
            val km = profile.minPerDay + (profile.maxPerDay - profile.minPerDay) * 0.5 * random.nextDouble()
            roundTarget(km, 0.5) * 1000.0 to null
        }
        MetricCapability.ACTIVITY_DURATION in capabilities.supportedMetrics && random.nextBoolean() -> {
            null to roundTarget(15.0 + 60.0 * random.nextDouble(), 5.0) * 60.0
        }
        else -> null to null
    }

    private fun stepsGoal(random: Random, period: PeriodKind, days: Int, factor: Double): List<GoalSpec> =
        if (MetricCapability.DAILY_STEPS !in capabilities.supportedMetrics) {
            singleSportCount(random, period, days, factor)
        } else {
            val perDay = 6000.0 + 5000.0 * random.nextDouble() * factor
            val total = roundTarget((perDay * days).coerceIn(8000.0, 1_500_000.0), 1000.0)
            listOf(GoalSpec("steps", GoalKind.STEPS, total))
        }

    private fun activeCaloriesGoal(random: Random, period: PeriodKind, days: Int, factor: Double): List<GoalSpec> =
        if (MetricCapability.ACTIVITY_CALORIES !in capabilities.supportedMetrics) {
            singleSportCount(random, period, days, factor)
        } else {
            val perDay = 250.0 + 250.0 * random.nextDouble() * factor
            val total = roundTarget((perDay * days).coerceIn(500.0, 45_000.0), 100.0)
            listOf(GoalSpec("kcal", GoalKind.ACTIVE_CALORIES_KCAL, total))
        }

    private fun combinedGoals(random: Random, period: PeriodKind, days: Int, factor: Double): List<GoalSpec> {
        if (profiles.size < 2) return singleSportCount(random, period, days, factor)
        val first = profiles.random(random)
        val second = profiles.filter { it.sportId != first.sportId }.random(random)
        val goals = ArrayList<GoalSpec>()
        val useDistance = MetricCapability.ACTIVITY_DISTANCE in capabilities.supportedMetrics
        val useDuration = MetricCapability.ACTIVITY_DURATION in capabilities.supportedMetrics
        if (useDistance && random.nextBoolean()) {
            val km = roundTarget((first.minPerDay + (first.maxPerDay - first.minPerDay) * random.nextDouble()) * days * factor, 0.5)
            val minKm = if (random.nextBoolean()) {
                roundTarget(minOf(km, max(first.minPerDay, km * (0.15 + 0.15 * random.nextDouble()))), 0.5)
            } else null
            goals += GoalSpec("first_distance", GoalKind.TOTAL_DISTANCE_METERS, km * 1000.0, sports = setOf(first.sportId),
                minActivityDistanceMeters = minKm?.times(1000.0))
        } else {
            val min = activityMinimum(first, random)
            goals += GoalSpec("first_sessions", GoalKind.ACTIVITY_COUNT,
                countTarget(period, days, factor, random).toDouble(), sports = setOf(first.sportId),
                minActivityDistanceMeters = min.first, minActivityDurationSeconds = min.second)
        }
        if (useDuration && random.nextBoolean()) {
            val minutes = roundTarget((300.0 + 1500.0 * random.nextDouble()) * (days / 7.0) * factor / 60.0, 5.0)
                .coerceAtLeast(15.0)
            val minMinutes = if (random.nextBoolean()) {
                roundTarget(minOf(minutes, max(10.0, minutes * (0.2 + 0.2 * random.nextDouble()))), 5.0)
            } else null
            goals += GoalSpec("second_duration", GoalKind.TOTAL_DURATION_SECONDS, minutes * 60.0,
                sports = setOf(second.sportId), minActivityDurationSeconds = minMinutes?.times(60.0))
        } else {
            val min = activityMinimum(second, random)
            goals += GoalSpec("second_sessions", GoalKind.ACTIVITY_COUNT,
                countTarget(period, days, factor, random).toDouble(), sports = setOf(second.sportId),
                minActivityDistanceMeters = min.first, minActivityDurationSeconds = min.second)
        }
        return goals.ifEmpty { listOf(GoalSpec("sessions", GoalKind.ACTIVITY_COUNT, 1.0)) }
    }

    private fun countTarget(period: PeriodKind, days: Int, factor: Double, random: Random): Int {
        val base = when (period) {
            PeriodKind.DAY -> 1
            PeriodKind.WEEKEND -> 1 + random.nextInt(2)
            PeriodKind.WEEK -> 1 + random.nextInt(4)
            PeriodKind.MONTH -> 2 + random.nextInt(9)
            PeriodKind.QUARTER -> 5 + random.nextInt(25)
            PeriodKind.YEAR -> 20 + random.nextInt(100)
            else -> max(1, days / 7)
        }
        return (base * factor).roundToInt().coerceIn(1, max(1, days))
    }

    private fun roundTarget(value: Double, step: Double): Double {
        if (!value.isFinite() || value <= 0.0) return step
        return (value / step).roundToInt().coerceAtLeast(1) * step
    }

    private fun titleFor(goals: List<GoalSpec>, period: PeriodKind): String {
        val periodText = when (period) {
            PeriodKind.DAY -> "am Tag"
            PeriodKind.WEEKEND -> "am Wochenende"
            PeriodKind.WEEK -> "pro Woche"
            PeriodKind.MONTH -> "pro Monat"
            PeriodKind.QUARTER -> "pro Quartal"
            PeriodKind.YEAR -> "pro Jahr"
            PeriodKind.CUSTOM -> "im Zeitraum"
        }
        val parts = goals.joinToString(" + ") { goal ->
            val name = goal.sports.singleOrNull()?.let { id -> profiles.firstOrNull { it.sportId == id }?.name }
                ?: goal.sportGroup?.let { groupName(it) }
            when (goal.kind) {
                GoalKind.ACTIVITY_COUNT -> "${goal.target.toInt()}× ${name ?: "Einheiten"}"
                GoalKind.TOTAL_DISTANCE_METERS -> "${formatNumber(goal.target / 1000.0)} km ${name ?: ""}".trim()
                GoalKind.TOTAL_DURATION_SECONDS -> "${formatNumber(goal.target / 60.0)} Minuten ${name ?: ""}".trim()
                GoalKind.ACTIVE_CALORIES_KCAL -> "${goal.target.toInt()} aktive kcal"
                GoalKind.STEPS -> "${goal.target.toLong()} Schritte"
                GoalKind.DISTINCT_SPORTS -> "${goal.target.toInt()} Sportarten"
                GoalKind.DISTINCT_ACTIVE_DAYS -> "${goal.target.toInt()} aktive Tage"
                GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> "${goal.target.toInt()} Sportarten mit je ${goal.perSportMinActivities} Einheiten"
                GoalKind.SINGLE_ACTIVITY_THRESHOLD -> {
                    val value = when (goal.singleActivityMetric) {
                        SingleActivityMetric.DURATION_SECONDS -> "${formatNumber(goal.target / 60.0)} Minuten"
                        else -> "${formatNumber(goal.target / 1000.0)} km"
                    }
                    "Einzelaktivität $value ${name ?: ""}".trim()
                }
            } + minimumText(goal)
        }
        return "$parts $periodText"
    }

    private fun minimumText(goal: GoalSpec): String {
        val parts = ArrayList<String>()
        goal.minActivityDistanceMeters?.let { parts += "≥ ${formatNumber(it / 1000.0)} km" }
        goal.minActivityDurationSeconds?.let { parts += "≥ ${formatNumber(it / 60.0)} Minuten" }
        return if (parts.isEmpty()) "" else " (je Aktivität: ${parts.joinToString(", ")})"
    }

    private fun groupName(group: SportGroup): String = when (group) {
        SportGroup.ENDURANCE -> "Ausdauer"
        SportGroup.STRENGTH -> "Kraft"
        SportGroup.MOBILITY -> "Mobilität"
        SportGroup.GYMNASTICS -> "Gymnastik"
        SportGroup.YOGA -> "Yoga"
    }

    private fun formatNumber(value: Double): String {
        val rounded = (value * 10).roundToInt() / 10.0
        return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
    }

    companion object {
        private const val MAX_ATTEMPTS_FACTOR = 60
        private val PERIODS = listOf(PeriodKind.WEEKEND, PeriodKind.WEEK, PeriodKind.MONTH, PeriodKind.QUARTER)

        private fun daysFor(period: PeriodKind): Int = when (period) {
            PeriodKind.DAY -> 1
            PeriodKind.WEEKEND -> 2
            PeriodKind.WEEK -> 7
            PeriodKind.MONTH -> 30
            PeriodKind.QUARTER -> 90
            PeriodKind.YEAR -> 365
            PeriodKind.CUSTOM -> 30
        }

        /** Deterministic semantic fingerprint, independent of the identifier and human description. */
        fun fingerprint(rule: ChallengeRule): String {
            fun sortedDouble(v: Double): String = java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
            val canonical = buildString {
                append("v").append(rule.schemaVersion).append('|')
                append(rule.period.kind).append(',').append(rule.period.customStartEpochDay ?: "").append(',')
                    .append(rule.period.customEndEpochDayExclusive ?: "").append('|')
                append(rule.difficulty).append('|')
                append(rule.medals.bronzeRatio).append(',').append(rule.medals.silverRatio).append(',')
                    .append(rule.medals.goldRatio).append('|')
                rule.goals.forEach { g ->
                    append(g.id).append(':').append(g.kind).append(':').append(sortedDouble(g.target)).append(':')
                    append(g.sports.sorted().joinToString(",")).append(':').append(g.sportGroup ?: "").append(':')
                    append(g.singleActivityMetric ?: "").append(':').append(g.perSportMinActivities ?: "").append(':')
                    append(g.minActivityDurationSeconds ?: "").append(':').append(g.minActivityDistanceMeters ?: "").append(';')
                }
                append('|').append(rule.repetition.enabled).append(',').append(rule.repetition.interval ?: "")
                    .append(',').append(rule.repetition.maxInstances)
            }
            return sha256(canonical).take(32)
        }

        /** Stable content-derived identifier of a generated rule. */
        fun stableId(rule: ChallengeRule): String = "generated-" + fingerprint(rule).take(16)

        /** Stable content-derived identifier of a custom rule, including its user-facing title. */
        fun customRuleId(title: String, rule: ChallengeRule): String =
            "custom-" + sha256(title.trim() + "|" + fingerprint(rule)).take(12)

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

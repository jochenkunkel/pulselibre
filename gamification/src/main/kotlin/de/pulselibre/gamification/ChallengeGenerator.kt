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
            val fingerprint = fingerprint(candidate)
            if (!known.add(fingerprint)) continue
            if (!knownIds.add(candidate.ruleId)) continue
            result += candidate
        }
        return result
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
            // Explicit default achievement tiers: bronze = all goals, silver/gold require documented overachievement.
            medals = MedalSpec(bronzeRatio = 1.0, silverRatio = 1.25, goldRatio = 1.5),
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
            MetricCapability.ACTIVITY_DISTANCE in capabilities.supportedMetrics && random.nextBoolean() -> {
                val raw = profile.minPerDay + (profile.maxPerDay - profile.minPerDay) * random.nextDouble()
                val km = roundTarget(raw * days * factor, 0.5)
                listOf(
                    GoalSpec("distance", GoalKind.TOTAL_DISTANCE_METERS, km * 1000.0, sports = setOf(profile.sportId)),
                )
            }
            MetricCapability.ACTIVITY_DURATION in capabilities.supportedMetrics -> {
                val raw = (300.0 + 2400.0 * random.nextDouble()) * (days / 7.0) * factor
                val minutes = roundTarget(raw / 60.0, 5.0).coerceAtLeast(15.0)
                listOf(
                    GoalSpec("duration", GoalKind.TOTAL_DURATION_SECONDS, minutes * 60.0, sports = setOf(profile.sportId)),
                )
            }
            else -> listOf(
                GoalSpec("sessions", GoalKind.ACTIVITY_COUNT, countTarget(period, days, factor, random).toDouble(),
                    sports = setOf(profile.sportId)),
            )
        }
    }

    private fun singleSportCount(random: Random, period: PeriodKind, days: Int, factor: Double): List<GoalSpec> {
        val profile = profiles.random(random)
        return listOf(
            GoalSpec("sessions", GoalKind.ACTIVITY_COUNT, countTarget(period, days, factor, random).toDouble(),
                sports = setOf(profile.sportId)),
        )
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
            goals += GoalSpec("first_distance", GoalKind.TOTAL_DISTANCE_METERS, km * 1000.0, sports = setOf(first.sportId))
        } else {
            goals += GoalSpec("first_sessions", GoalKind.ACTIVITY_COUNT,
                countTarget(period, days, factor, random).toDouble(), sports = setOf(first.sportId))
        }
        if (useDuration && random.nextBoolean()) {
            val minutes = roundTarget((300.0 + 1500.0 * random.nextDouble()) * (days / 7.0) * factor / 60.0, 5.0)
                .coerceAtLeast(15.0)
            goals += GoalSpec("second_duration", GoalKind.TOTAL_DURATION_SECONDS, minutes * 60.0,
                sports = setOf(second.sportId))
        } else {
            goals += GoalSpec("second_sessions", GoalKind.ACTIVITY_COUNT,
                countTarget(period, days, factor, random).toDouble(), sports = setOf(second.sportId))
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
                GoalKind.SINGLE_ACTIVITY_THRESHOLD -> "Einzelaktivität ${formatNumber(goal.target)}"
            }
        }
        return "$parts $periodText"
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
                    append(g.singleActivityMetric ?: "").append(':').append(g.perSportMinActivities ?: "").append(';')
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

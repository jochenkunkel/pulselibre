package de.pulselibre.gamification

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Local activity history of the last 28 days, used only for voluntary suggestions (never automatic enrollment). */
data class LocalHistorySummary(
    val activeDaysLast28: Int,
    val activitiesLast28: Int,
    val sportsLast28: Set<Int>,
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double,
) {
    val hasEnoughHistory: Boolean get() = activeDaysLast28 >= MIN_ACTIVE_DAYS

    companion object {
        const val MIN_ACTIVE_DAYS = 4
    }
}

data class SuggestRequest(
    val seed: Long,
    val today: LocalDate,
    val zone: ZoneId,
    val history: LocalHistorySummary,
    val existingFingerprints: Set<String>,
    val existingRuleIds: Set<String> = emptySet(),
    val perDifficulty: Int = 1,
) {
    init {
        require(perDifficulty in 1..5) { "perDifficulty must be between 1 and 5" }
    }
}

data class SuggestedChallenge(
    val rule: ChallengeRule,
    val historySufficient: Boolean,
    /** True when the suggestion deliberately matches the user's recent sports. */
    val matchesRecentSports: Boolean,
)

/**
 * Offline personalization for voluntary suggestions (#1381 AP3). Insufficient local history yields only
 * conservative easy/normal suggestions; sufficient history offers easy/normal/challenging variants, preferring
 * sports from the recent local history. Targets come from the generator's validated range, never from an
 * automatic performance increase; existing fingerprints are excluded.
 */
object SuggestionPlanner {
    private val CONSERVATIVE_DIFFICULTIES = listOf(Difficulty.EASY, Difficulty.NORMAL)
    private val FULL_DIFFICULTIES = listOf(Difficulty.EASY, Difficulty.NORMAL, Difficulty.CHALLENGING)

    fun summarize(activities: List<ActivityRecord>, today: LocalDate, zone: ZoneId): LocalHistorySummary {
        val firstDay = today.minusDays(27)
        val clean = ChallengeEngine.normaliseActivities(activities).filter { activity ->
            val day = Instant.ofEpochMilli(activity.startedAtMs).atZone(zone).toLocalDate()
            !day.isBefore(firstDay) && !day.isAfter(today)
        }
        return LocalHistorySummary(
            activeDaysLast28 = clean.map { Instant.ofEpochMilli(it.startedAtMs).atZone(zone).toLocalDate() }.toSet().size,
            activitiesLast28 = clean.size,
            sportsLast28 = clean.map { it.sportId }.filter { it != SportIds.GENERIC }.toSet(),
            totalDistanceMeters = clean.sumOf { it.distanceMeters ?: 0.0 },
            totalDurationSeconds = clean.sumOf { it.durationSeconds ?: 0.0 },
        )
    }

    fun suggest(
        request: SuggestRequest,
        generator: ChallengeGenerator = ChallengeGenerator(),
        catalogFingerprints: Set<String> = ChallengeCatalog.TEMPLATES.map { ChallengeGenerator.fingerprint(it.rule) }.toSet(),
    ): List<SuggestedChallenge> {
        val sufficient = request.history.hasEnoughHistory
        val difficulties = if (sufficient) FULL_DIFFICULTIES else CONSERVATIVE_DIFFICULTIES
        val knownFingerprints = request.existingFingerprints.toMutableSet()
        knownFingerprints.addAll(catalogFingerprints)
        val knownIds = request.existingRuleIds.toMutableSet()
        val result = ArrayList<SuggestedChallenge>()
        var offset = 0
        for (difficulty in difficulties) {
            val candidates = ArrayList<ChallengeRule>()
            repeat(12) {
                val seed = mixSeed(request.seed, difficulty.ordinal, offset++)
                val generated = generator.generate(
                    GeneratorRequest(
                        seed = seed,
                        count = 1,
                        difficulty = difficulty,
                        existingFingerprints = knownFingerprints,
                        existingRuleIds = knownIds,
                    )
                )
                if (generated.isNotEmpty()) {
                    val rule = generated.single()
                    candidates += rule
                    knownFingerprints += ChallengeGenerator.fingerprint(rule)
                    knownIds += rule.ruleId
                }
            }
            if (candidates.isEmpty()) continue
            val chosen = if (sufficient) {
                candidates.sortedWith(
                    compareByDescending<ChallengeRule> { recentSportsOverlap(it, request.history.sportsLast28) }
                        .thenBy { ruleIndex(candidates, it) }
                )
            } else candidates
            chosen.take(request.perDifficulty).forEach { rule ->
                val overlap = recentSportsOverlap(rule, request.history.sportsLast28) > 0
                result += SuggestedChallenge(rule, historySufficient = sufficient, matchesRecentSports = overlap)
            }
        }
        return result
    }

    internal fun recentSportsOverlap(rule: ChallengeRule, recentSports: Set<Int>): Int {
        if (recentSports.isEmpty()) return 0
        return rule.goals.sumOf { goal ->
            when {
                goal.sports.isNotEmpty() -> goal.sports.count { it in recentSports }
                goal.sportGroup != null -> SportGroups.sportsOf(goal.sportGroup).count { it in recentSports }
                else -> 0
            }
        }
    }

    private fun ruleIndex(candidates: List<ChallengeRule>, rule: ChallengeRule): Int =
        candidates.indexOfFirst { it.ruleId == rule.ruleId }

    private fun mixSeed(seed: Long, difficulty: Int, offset: Int): Long {
        var x = seed xor (difficulty.toLong() * 0x9E3779B97F4A7C15uL.toLong()) xor (offset.toLong() * 0xBF58476D1CE4E5B9uL.toLong())
        x = x xor (x ushr 30)
        x *= -4658895280553007687L
        x = x xor (x ushr 27)
        x *= -7723592293110705685L
        return x xor (x ushr 31)
    }
}

/** Maps typed daily series to streak observations without treating missing days as zero. */
object StreakDataMapper {
    fun fromDailyValues(
        metric: StreakMetric,
        values: Map<LocalDate, Double?>,
        today: LocalDate,
        dynamicStepGoals: Map<LocalDate, Int> = emptyMap(),
        energyLevelTargets: Map<LocalDate, Double> = emptyMap(),
        energyGoalSupported: Boolean = false,
        sourceDeviceId: String = "source",
        completeness: Map<LocalDate, DayCompleteness> = emptyMap(),
        profileStepGoals: Map<LocalDate, Int> = emptyMap(),
    ): StreakData {
        val days = (values.keys + completeness.keys).toSortedSet()
        val observations = days.mapNotNull { day ->
            val declared = completeness[day]
            val value = values[day]?.takeIf { it.isFinite() && it >= 0.0 }
            if (value == null) {
                if (declared == null) return@mapNotNull null
                return@mapNotNull StreakObservation(
                    day = day,
                    value = null,
                    completeness = declared,
                    sourceDeviceId = sourceDeviceId,
                    sourceRecordId = "${metric.name.lowercase()}-$day",
                )
            }
            // Absent explicit source completeness evidence a day is never treated as complete: today is running and
            // a past day without evidence is unknown, never an invented completed measurement.
            val dayCompleteness = declared ?: if (day == today) DayCompleteness.PARTIAL else DayCompleteness.UNKNOWN
            StreakObservation(
                day = day,
                value = value,
                completeness = dayCompleteness,
                sourceDeviceId = sourceDeviceId,
                sourceRecordId = "${metric.name.lowercase()}-$day",
            )
        }
        return StreakData(
            observations = observations,
            dynamicStepGoals = dynamicStepGoals,
            energyLevelTargets = energyLevelTargets,
            energyGoalSupported = energyGoalSupported,
            profileStepGoals = profileStepGoals,
        )
    }
}

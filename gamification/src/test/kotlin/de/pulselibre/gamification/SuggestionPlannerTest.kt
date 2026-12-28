package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class SuggestionPlannerTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val today = LocalDate.of(2026, 12, 25)

    private fun activity(day: LocalDate, sport: Int, hour: Int = 18) = ActivityRecord(
        "d", "$day-$sport-$hour", sport,
        day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli(),
        1_800.0, 5_000.0,
    )

    @Test fun summarizesOnlyLast28DaysAndValidActivities() {
        val activities = listOf(
            activity(today, SportIds.RUNNING),
            activity(today.minusDays(1), SportIds.RUNNING),
            activity(today.minusDays(28), SportIds.CYCLING), // outside window
            ActivityRecord("d", "invalid", SportIds.RUNNING, today.atStartOfDay(zone).toInstant().toEpochMilli(), 0.0),
        )
        val summary = SuggestionPlanner.summarize(activities, today, zone)
        assertEquals(2, summary.activeDaysLast28)
        assertEquals(2, summary.activitiesLast28)
        assertEquals(setOf(SportIds.RUNNING), summary.sportsLast28)
        assertEquals(10_000.0, summary.totalDistanceMeters, 0.0)
        assertFalse(summary.hasEnoughHistory)
    }

    @Test fun insufficientHistoryYieldsOnlyConservativeEasyAndNormalSuggestions() {
        val history = LocalHistorySummary(1, 1, setOf(SportIds.RUNNING), 5_000.0, 1_800.0)
        val suggestions = SuggestionPlanner.suggest(SuggestRequest(seed = 7L, today = today, zone = zone, history = history, existingFingerprints = emptySet()))
        assertEquals(2, suggestions.size)
        assertTrue(suggestions.all { !it.historySufficient })
        assertEquals(setOf(Difficulty.EASY, Difficulty.NORMAL), suggestions.map { it.rule.difficulty }.toSet())
        assertTrue(suggestions.none { it.rule.difficulty == Difficulty.CHALLENGING })
    }

    @Test fun sufficientHistoryOffersAllDifficultiesAndPrefersRecentSports() {
        val history = LocalHistorySummary(
            activeDaysLast28 = 10, activitiesLast28 = 14,
            sportsLast28 = setOf(SportIds.SWIMMING), totalDistanceMeters = 20_000.0, totalDurationSeconds = 20_000.0,
        )
        val suggestions = SuggestionPlanner.suggest(SuggestRequest(seed = 99L, today = today, zone = zone, history = history, existingFingerprints = emptySet()))
        assertEquals(3, suggestions.size)
        assertTrue(suggestions.all { it.historySufficient })
        assertEquals(setOf(Difficulty.EASY, Difficulty.NORMAL, Difficulty.CHALLENGING), suggestions.map { it.rule.difficulty }.toSet())
        // At least one suggestion should prefer the user's recent sport when generated candidates contain it.
        assertTrue(suggestions.any { it.matchesRecentSports } || suggestions.all { SuggestionPlanner.recentSportsOverlap(it.rule, history.sportsLast28) == 0 })
    }

    @Test fun suggestionsAreDeterministicAvoidExistingAndNeverRepeat() {
        val history = LocalHistorySummary(10, 12, setOf(SportIds.RUNNING), 30_000.0, 30_000.0)
        val request = SuggestRequest(seed = 123L, today = today, zone = zone, history = history, existingFingerprints = emptySet(), perDifficulty = 2)
        val first = SuggestionPlanner.suggest(request)
        val second = SuggestionPlanner.suggest(request)
        assertEquals(first, second)
        assertEquals(6, first.size)
        val fingerprints = first.map { ChallengeGenerator.fingerprint(it.rule) }
        assertEquals(fingerprints.size, fingerprints.toSet().size)
        val catalog = ChallengeCatalog.TEMPLATES.map { ChallengeGenerator.fingerprint(it.rule) }.toSet()
        assertTrue(fingerprints.none { it in catalog })
        val existing = first.map { ChallengeGenerator.fingerprint(it.rule) }.toSet() + request.existingFingerprints
        val next = SuggestionPlanner.suggest(request.copy(existingFingerprints = existing))
        assertTrue(next.none { ChallengeGenerator.fingerprint(it.rule) in existing })
        assertTrue(next.none { it.rule.ruleId in first.map { f -> f.rule.ruleId } })
    }

    @Test fun streakDataMapperNeverInventsValuesForMissingOrInvalidDays() {
        val values = mapOf(
            today.minusDays(2) to 12_000.0,
            today.minusDays(1) to null,
            today to 11_000.0,
        )
        val withoutEvidence = StreakDataMapper.fromDailyValues(StreakMetric.STEPS, values, today, dynamicStepGoals = mapOf(today to 10_000))
        assertEquals(2, withoutEvidence.observations.size)
        assertEquals(DayCompleteness.UNKNOWN, withoutEvidence.observations.first { it.day == today.minusDays(2) }.completeness)
        assertEquals(DayCompleteness.PARTIAL, withoutEvidence.observations.first { it.day == today }.completeness)
        val data = StreakDataMapper.fromDailyValues(
            StreakMetric.STEPS, values, today, dynamicStepGoals = mapOf(today to 10_000),
            completeness = mapOf(today.minusDays(2) to DayCompleteness.COMPLETE, today to DayCompleteness.PARTIAL),
        )
        assertEquals(DayCompleteness.COMPLETE, data.observations.first { it.day == today.minusDays(2) }.completeness)
        assertTrue(data.observations.none { it.day == today.minusDays(1) })

        val result = StreakEngine.evaluate(StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000)), data, today)
        assertEquals(DayState.REACHED, result.days.first { it.day == today.minusDays(2) }.state)
        assertEquals(DayState.UNKNOWN, result.days.first { it.day == today.minusDays(1) }.state)
        assertEquals(DayState.OPEN, result.todayState)
        assertEquals(0, result.currentStreak)
        assertTrue(result.needsSync)
    }
}

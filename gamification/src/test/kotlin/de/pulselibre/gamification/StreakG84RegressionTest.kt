package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** G8.4 regression: long-running records, explicit retroactive fixed goals, schema/codec migration. */
class StreakG84RegressionTest {
    private val today = LocalDate.of(2026, 12, 25)

    private fun complete(day: LocalDate, value: Double, device: String = "band", record: String = "r-$day") =
        StreakObservation(day, value, DayCompleteness.COMPLETE, device, record)

    private fun fixedHistory(steps: Int = 12_000) = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(steps))

    @Test
    fun multiYearRecordAnd2000DayBadgeSurviveRegularEndDeviceSwitchAndCorrection() {
        val end = LocalDate.of(2015, 6, 30) // more than eleven years before today
        val start = end.minusDays(1999)
        val observations = (0 until 2000).map { offset ->
            val day = start.plusDays(offset.toLong())
            val value = 12_000.0 + (offset % 2) * 500.0
            complete(day, value, device = if (offset % 2 == 0) "band-a" else "band-b", record = "r$offset")
        }.toMutableList()
        // Same complete value reported by the second device after a device switch must count once.
        observations += complete(start.plusDays(500), 12_000.0, device = "band-b", record = "duplicate-500")

        val history = fixedHistory()
        val result = StreakEngine.evaluate(history, StreakData(observations), today)
        assertEquals(0, result.currentStreak) // regular end long ago; record/badges must remain
        assertEquals(2000, result.longestStreak)
        assertEquals(2000, result.totalSuccessfulDays)
        assertTrue(result.milestones.all { it.achieved })
        assertEquals(start.plusDays(1999), result.milestones.first { it.days == 2000 }.firstAchievedOn)
        assertEquals(DayState.REACHED, result.days.first { it.day == start.plusDays(500) }.state)
        assertEquals(1, result.days.count { it.day == start.plusDays(500) })

        // A later data correction (one day demonstrably below the goal) corrects the badge again.
        val corrected = observations.map {
            if (it.sourceRecordId == "r1000") it.copy(value = 1_000.0) else it
        }
        val correctedResult = StreakEngine.evaluate(history, StreakData(corrected), today)
        assertEquals(1000, correctedResult.longestStreak)
        assertTrue(correctedResult.milestones.first { it.days == 1000 }.achieved)
        assertFalse(correctedResult.milestones.first { it.days == 1500 }.achieved)
        assertFalse(correctedResult.milestones.first { it.days == 2000 }.achieved)
    }

    @Test
    fun historicalGoalsAndExplicitRetroactiveFixedGoalsAreSeparated() {
        val days = (0..9).map { today.minusDays(it.toLong()) }
        val history = StreakGoalHistory(listOf(
            GoalHistoryEntry(today.minusDays(100), StreakGoalSettings.stepsFixed(15_000)),
            GoalHistoryEntry(today.minusDays(5), StreakGoalSettings.stepsFixed(12_000)),
        ))
        val observations = days.map { complete(it, 12_000.0) }
        val data = StreakData(observations, dynamicStepGoals = days.associateWith { 20_000 })

        val normal = StreakEngine.evaluate(history, data, today)
        assertFalse(normal.retroactive)
        assertNull(normal.retroactiveFixedGoal)
        assertTrue(normal.days.filter { it.goal != null }.all { it.goalSource == StreakGoalSource.HISTORICAL_ACTUAL })
        assertTrue(normal.milestones.none { it.retroactive })
        assertEquals(6, normal.currentStreak) // today-5 .. today under the real 12k goal
        assertEquals(15_000.0, normal.days.first { it.day == today.minusDays(9) }.goal!!, 0.0)

        val retro = StreakEngine.evaluate(history, data, today, retroactiveFixedGoal = 12_000.0)
        assertTrue(retro.retroactive)
        assertEquals(12_000.0, retro.retroactiveFixedGoal!!, 0.0)
        assertTrue(retro.days.filter { it.goal != null }.all { it.goalSource == StreakGoalSource.RETROACTIVE_FIXED })
        assertTrue(retro.milestones.all { it.retroactive })
        assertEquals(10, retro.currentStreak)
        assertTrue(retro.days.all { it.goal == 12_000.0 }) // chosen fixed goal, no invented historical dynamic goals
        assertEquals(15000, (history.resolve(today.minusDays(9))!!.stepRule as StepGoalRule.Fixed).steps)
    }

    @Test
    fun retroactiveFixedGoalValidationAndPreferenceBoundary() {
        assertTrue(RetroactiveGoalPolicy.isValid(StreakMetric.STEPS, 12_000.0))
        assertTrue(RetroactiveGoalPolicy.isValid(StreakMetric.ACTIVE_CALORIES_KCAL, 450.0))
        assertTrue(RetroactiveGoalPolicy.isValid(StreakMetric.ACTIVE_MINUTES, 30.0))
        assertFalse(RetroactiveGoalPolicy.isValid(StreakMetric.STEPS, 12_000.5))
        assertFalse(RetroactiveGoalPolicy.isValid(StreakMetric.STEPS, 99.0))
        assertFalse(RetroactiveGoalPolicy.isValid(StreakMetric.STEPS, 100_001.0))
        assertFalse(RetroactiveGoalPolicy.isValid(StreakMetric.STEPS, Double.NaN))
        assertFalse(RetroactiveGoalPolicy.isValid(StreakMetric.ACTIVE_CALORIES_KCAL, 49.0))
        assertFalse(RetroactiveGoalPolicy.isValid(StreakMetric.ACTIVE_MINUTES, 1_441.0))
        assertFalse(RetroactiveGoalPolicy.isValid(StreakMetric.ENERGY_LEVEL, 80.0))

        val preferences = StreakPreferences().withRetroactiveFixedGoal(StreakMetric.STEPS, 10_000.0)
        assertEquals(mapOf(StreakMetric.STEPS to 10_000.0), preferences.retroactiveFixedGoals)
        assertEquals(12_000, (preferences.historyFor(StreakMetric.STEPS).resolve(today)!!.stepRule as StepGoalRule.Fixed).steps)
        assertTrue(preferences.withRetroactiveFixedGoal(StreakMetric.STEPS, null).retroactiveFixedGoals.isEmpty())
        var rejected = false
        try { preferences.withRetroactiveFixedGoal(StreakMetric.STEPS, 50.0) } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
    }

    @Test
    fun codecMigratesV2StateWithoutInventingRetroactiveGoalAndRoundTripsV3() {
        val history = StreakGoalHistory(listOf(
            GoalHistoryEntry(LocalDate.of(2017, 1, 1), StreakGoalSettings.stepsFixed(12_000)),
            GoalHistoryEntry(LocalDate.of(2024, 5, 1), StreakGoalSettings.stepsDynamic(10_000)),
        ))
        val state = GamificationState(
            preferences = StreakPreferences(
                enabledMetrics = setOf(StreakMetric.STEPS, StreakMetric.ACTIVE_MINUTES),
                histories = mapOf(
                    StreakMetric.STEPS to history,
                    StreakMetric.ACTIVE_MINUTES to StreakGoalHistory.of(StreakGoalSettings.activeMinutes(30.0)),
                ),
                pauseDates = setOf(LocalDate.of(2026, 12, 24)),
            ),
            suggestionNonce = 9L,
        )
        val encodedV3 = GamificationStateCodec.encode(state)
        assertTrue(encodedV3.contains("\"schemaVersion\":3"))
        assertEquals(state, GamificationStateCodec.decode(encodedV3))

        val legacyV2 = encodedV3
            .replaceFirst("\"schemaVersion\":3", "\"schemaVersion\":2")
            .replace(",\"retroactiveFixedGoals\":{}", "")
        assertFalse(legacyV2.contains("retroactiveFixedGoals"))
        val migrated = GamificationStateCodec.decode(legacyV2)
        assertEquals(GamificationState.SCHEMA_VERSION, migrated.schemaVersion)
        assertEquals(history, migrated.preferences.historyFor(StreakMetric.STEPS))
        assertEquals(setOf(LocalDate.of(2026, 12, 24)), migrated.preferences.pauseDates)
        assertTrue(migrated.preferences.retroactiveFixedGoals.isEmpty())
        assertEquals(9L, migrated.suggestionNonce)

        val withRetro = state.copy(
            preferences = state.preferences.withRetroactiveFixedGoal(StreakMetric.STEPS, 11_000.0),
        )
        val encodedRetro = GamificationStateCodec.encode(withRetro)
        assertTrue(encodedRetro.contains("\"retroactiveFixedGoals\":{\"STEPS\":11000}"))
        assertEquals(withRetro, GamificationStateCodec.decode(encodedRetro))
    }

    @Test
    fun sharePlanMarksRetroactiveFixedGoalAndNeverClaimsHistoricalUnbrokenRun() {
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(15_000), today.minusDays(20))
        val observations = (0..9).map { complete(today.minusDays(it.toLong()), 12_000.0) }
        val retro = StreakEngine.evaluate(history, StreakData(observations), today, retroactiveFixedGoal = 12_000.0)
        val plan = GamificationSharePlanner.planStreak(retro, history)
        assertTrue(plan.retroactive)
        assertFalse(plan.unbrokenFixedGoal)
        assertFalse(plan.variableGoal)
        assertEquals(12_000.0, plan.fixedGoalValue!!, 0.0)
        assertEquals(10, plan.days)
        assertTrue(plan.highestBadge != null && plan.highestBadge.retroactive)
        assertEquals(7, plan.highestBadge!!.days)
    }
}

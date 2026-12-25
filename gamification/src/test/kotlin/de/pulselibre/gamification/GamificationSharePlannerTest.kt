package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class GamificationSharePlannerTest {
    private val today = LocalDate.of(2027, 1, 10)

    private fun completeDay(day: LocalDate, value: Double) =
        StreakObservation(day, value, DayCompleteness.COMPLETE, "band", "r-$day")

    private fun history(settings: StreakGoalSettings, from: LocalDate = today.minusDays(500)) = StreakGoalHistory.of(settings, from)

    private fun evaluate(
        history: StreakGoalHistory,
        observations: List<StreakObservation>,
        pauseDates: Set<LocalDate> = emptySet(),
        retroactive: Double? = null,
        dynamicGoals: Map<LocalDate, Int> = emptyMap(),
    ) = StreakEngine.evaluate(
        history,
        StreakData(observations, dynamicStepGoals = dynamicGoals),
        today,
        pauseDates = pauseDates,
        retroactiveFixedGoal = retroactive,
    )

    @Test fun unbrokenFixedRunAllowsInFollowWordingOnlyWhenTruthful() {
        val start = today.minusDays(369)
        val history = history(StreakGoalSettings.stepsFixed(12_000))
        val observations = (0..369).map { completeDay(start.plusDays(it.toLong()), 12_000.0) }
        val plan = GamificationSharePlanner.planStreak(evaluate(history, observations), history)
        assertEquals(370, plan.days)
        assertTrue(plan.unbrokenFixedGoal)
        assertFalse(plan.containsPause)
        assertFalse(plan.retroactive)
        assertFalse(plan.variableGoal)
        assertFalse(plan.usesLongestRecord)
        assertEquals(12_000.0, plan.fixedGoalValue!!, 0.0)
        assertEquals(start, plan.runStart)
        assertEquals(today, plan.runEnd)
        assertEquals(365, plan.highestBadge?.days)
        assertEquals(500, plan.nextBadge)
    }

    @Test fun pausePreventsUnbrokenWordingAndIsMarkedExplicitly() {
        val start = today.minusDays(9)
        val history = history(StreakGoalSettings.stepsFixed(12_000))
        val observations = (0..9).map { completeDay(start.plusDays(it.toLong()), 12_001.0) }
        val pause = today.minusDays(4)
        val evaluation = evaluate(history, observations, pauseDates = setOf(pause))
        val plan = GamificationSharePlanner.planStreak(evaluation, history)
        assertEquals(9, plan.days)
        assertTrue(plan.containsPause)
        assertFalse(plan.unbrokenFixedGoal)
    }

    @Test fun dynamicGoalIsVariableAndNeverClaimsOneFixedThreshold() {
        val start = today.minusDays(9)
        val history = history(StreakGoalSettings.stepsDynamic(10_000))
        val observations = (0..9).map { completeDay(start.plusDays(it.toLong()), 12_000.0) }
        val goals = (0..9).associate { offset -> start.plusDays(offset.toLong()) to 11_000 }
        val plan = GamificationSharePlanner.planStreak(evaluate(history, observations, dynamicGoals = goals), history)
        assertEquals(10, plan.days)
        assertTrue(plan.variableGoal)
        assertFalse(plan.unbrokenFixedGoal)
        assertNull(plan.fixedGoalValue)
    }

    @Test fun retroactiveEvaluationIsNeverPresentedAsNormalUnbrokenRun() {
        val start = today.minusDays(9)
        val history = history(StreakGoalSettings.stepsFixed(20_000))
        val observations = (0..9).map { completeDay(start.plusDays(it.toLong()), 12_000.0) }
        val plan = GamificationSharePlanner.planStreak(evaluate(history, observations, retroactive = 12_000.0), history)
        assertEquals(10, plan.days)
        assertTrue(plan.retroactive)
        assertFalse(plan.unbrokenFixedGoal)
    }

    @Test fun goalChangeWithinRunMakesGoalVariable() {
        val start = today.minusDays(9)
        val history = StreakGoalHistory(listOf(
            GoalHistoryEntry(today.minusDays(30), StreakGoalSettings.stepsFixed(10_000)),
            GoalHistoryEntry(today.minusDays(4), StreakGoalSettings.stepsFixed(11_000)),
        ))
        val observations = (0..9).map { completeDay(start.plusDays(it.toLong()), 12_000.0) }
        val plan = GamificationSharePlanner.planStreak(evaluate(history, observations), history)
        assertEquals(10, plan.days)
        assertTrue(plan.variableGoal)
        assertFalse(plan.unbrokenFixedGoal)
    }

    @Test fun endedStreakSharesVerifiedLongestRecord() {
        val start = today.minusDays(20)
        val history = history(StreakGoalSettings.stepsFixed(10_000))
        val observations = (0..6).map { completeDay(start.plusDays(it.toLong()), 10_500.0) } +
            (7..20).map { completeDay(start.plusDays(it.toLong()), 5_000.0) }
        val plan = GamificationSharePlanner.planStreak(evaluate(history, observations), history)
        assertEquals(0, evaluate(history, observations).currentStreak)
        assertEquals(7, plan.days)
        assertTrue(plan.usesLongestRecord)
        assertTrue(plan.unbrokenFixedGoal)
        assertEquals(7, plan.highestBadge?.days)
    }

    @Test fun unknownDaysWithoutVerifiedRunYieldNoSuccessClaim() {
        val history = history(StreakGoalSettings.stepsFixed(10_000))
        val evaluation = evaluate(history, emptyList())
        val plan = GamificationSharePlanner.planStreak(evaluation, history)
        assertEquals(0, plan.days)
        assertFalse(plan.unbrokenFixedGoal)
        assertTrue(evaluation.needsSync || evaluation.provisional)
        assertNull(plan.runStart)

        // A single verified historical day is a run of length 1, never zero or an invented multi-day claim.
        val oneDayPlan = GamificationSharePlanner.planStreak(
            evaluate(history, listOf(completeDay(today.minusDays(2), 10_000.0))), history
        )
        assertEquals(1, oneDayPlan.days)
        assertTrue(oneDayPlan.unbrokenFixedGoal)
        assertTrue(oneDayPlan.usesLongestRecord)
    }
}

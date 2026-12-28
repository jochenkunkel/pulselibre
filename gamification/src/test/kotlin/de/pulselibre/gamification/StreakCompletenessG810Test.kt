package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class StreakCompletenessG810Test {
    private val today = LocalDate.of(2026, 12, 27)

    @Test
    fun reliablePartialLowerBoundCanProveSuccessButCannotProveFailure() {
        val metrics = listOf(
            StreakGoalSettings.stepsFixed(10_000) to 12_000.0,
            StreakGoalSettings.activeCalories(500.0) to 700.0,
            StreakGoalSettings.activeMinutes(45.0) to 50.0,
        )
        for ((settings, above) in metrics) {
            val reached = StreakEngine.evaluate(
                StreakGoalHistory.of(settings),
                StreakData(listOf(StreakObservation(today, above, DayCompleteness.PARTIAL))),
                today,
            )
            assertEquals(settings.metric.name, DayState.REACHED, reached.todayState)
            assertEquals(1, reached.currentStreak)

            val below = StreakEngine.evaluate(
                StreakGoalHistory.of(settings),
                StreakData(listOf(StreakObservation(today.minusDays(1), above / 2.0, DayCompleteness.PARTIAL))),
                today,
            )
            assertEquals(settings.metric.name, DayState.UNKNOWN, below.days.first { it.day == today.minusDays(1) }.state)
            assertTrue(below.needsSync)
            assertFalse(below.days.first { it.day == today.minusDays(1) }.state == DayState.NOT_REACHED)
        }
    }

    @Test
    fun completeBelowIsFailureAndUnknownIsNeverSuccessEvenWithRetainedNumber() {
        val cases = listOf(
            StreakGoalSettings.stepsFixed(10_000) to 10_000.0,
            StreakGoalSettings.activeCalories(500.0) to 500.0,
            StreakGoalSettings.activeMinutes(45.0) to 45.0,
        )
        for ((settings, goal) in cases) {
            val below = StreakEngine.evaluate(
                StreakGoalHistory.of(settings),
                StreakData(listOf(StreakObservation(today.minusDays(1), goal - 1.0, DayCompleteness.COMPLETE))),
                today,
            )
            assertEquals(settings.metric.name, DayState.NOT_REACHED, below.days.first { it.day == today.minusDays(1) }.state)

            val unknown = StreakEngine.evaluate(
                StreakGoalHistory.of(settings),
                StreakData(listOf(StreakObservation(today, goal * 2.0, DayCompleteness.UNKNOWN))),
                today,
            )
            assertEquals(settings.metric.name, DayState.UNKNOWN, unknown.todayState)
            assertTrue(unknown.needsSync)
        }
    }
}

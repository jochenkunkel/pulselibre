package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class StreakCardModelTest {
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 29)

    private fun evaluation(
        value: Double?,
        completeness: DayCompleteness,
        goal: StreakGoalSettings = StreakGoalSettings.stepsFixed(12_000),
        paused: Boolean = false,
    ): StreakEvaluation {
        val history = StreakGoalHistory.of(goal, today.minusDays(400))
        val data = StreakData(observations = listOf(StreakObservation(today, value, completeness, "dev", "s1")))
        return StreakEngine.evaluate(history, data, today, pauseDates = if (paused) setOf(today) else emptySet())
    }

    @Test fun progressFractionIsNullWithoutEvidenceAndClampsAt100Percent() {
        val open = evaluation(6_000.0, DayCompleteness.PARTIAL)
        assertEquals(DayState.OPEN, open.todayState)
        assertEquals(0.5f, StreakCardModel.progressFraction(open)!!, 1e-6f)

        val reached = evaluation(15_250.0, DayCompleteness.PARTIAL)
        assertEquals(DayState.REACHED, reached.todayState)
        assertEquals("progress above 100% is visually clamped", 1f, StreakCardModel.progressFraction(reached)!!, 0f)

        assertNull("unknown value must not invent ring progress", StreakCardModel.progressFraction(
            evaluation(null, DayCompleteness.UNKNOWN),
        ))
        assertNull("paused day must not show success fill", StreakCardModel.progressFraction(
            evaluation(15_250.0, DayCompleteness.PARTIAL, paused = true),
        ))
        assertNull("missing dynamic goal must not invent goal fill", StreakCardModel.progressFraction(
            evaluation(15_250.0, DayCompleteness.PARTIAL, DYNAMIC_GOAL_SETTINGS),
        ))
    }

    @Test fun daySymbolsAreDistinctForAllFiveStates() {
        val symbols = DayState.entries.map(StreakCardModel::daySymbol)
        assertEquals("each state needs an unambiguous symbol in addition to colour", 5, symbols.toSet().size)
        assertTrue(symbols.all { it.isNotBlank() })
    }

    @Test fun displayDaysUsesCurrentRunOrRecordFallbackWithoutInventingZeroSuccess() {
        val reached = evaluation(13_000.0, DayCompleteness.COMPLETE)
        assertEquals(1, StreakCardModel.displayDays(reached))
        val open = evaluation(5_000.0, DayCompleteness.COMPLETE)
        assertEquals(0, StreakCardModel.displayDays(open))
    }

    private companion object {
        val DYNAMIC_GOAL_SETTINGS = StreakGoalSettings.stepsDynamic(15_000)
    }
}

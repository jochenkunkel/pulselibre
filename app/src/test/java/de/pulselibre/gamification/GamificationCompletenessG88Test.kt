package de.pulselibre.gamification

import de.pulselibre.MonitoringDailyTotals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** G8.8-C: only explicit source evidence certifies a complete day; partial values never become failure. */
class GamificationCompletenessG88Test {
    private val zone = ZoneId.of("Europe/Berlin")
    private val today = LocalDate.of(2026, 12, 26)
    private val yesterday = today.minusDays(1)

    private fun at(day: LocalDate, hour: Int, minute: Int = 0): Instant =
        day.atTime(hour, minute).atZone(zone).toInstant()

    private fun ms(day: LocalDate, hour: Int, minute: Int = 0) = at(day, hour, minute).toEpochMilli()

    private fun evaluate(
        metric: StreakMetric,
        values: Map<LocalDate, GamificationDailyValue>,
        goal: Double = if (metric == StreakMetric.STEPS) 12_000.0 else 500.0,
    ): StreakEngineResultLike {
        val settings = when (metric) {
            StreakMetric.STEPS -> StreakGoalSettings.stepsFixed(goal.toInt())
            StreakMetric.ACTIVE_CALORIES_KCAL -> StreakGoalSettings.activeCalories(goal)
            StreakMetric.ACTIVE_MINUTES -> StreakGoalSettings.activeMinutes(goal)
            StreakMetric.ENERGY_LEVEL -> StreakGoalSettings.energyLevel()
        }
        val data = StreakDataMapper.fromDailyValues(
            metric,
            values.mapValues { it.value.value },
            today,
            completeness = values.mapValues { it.value.completeness },
        )
        val eval = StreakEngine.evaluate(StreakGoalHistory.of(settings, today.minusDays(10)), data, today)
        return StreakEngineResultLike(eval.days.firstOrNull { it.day == yesterday }?.state, eval.days.firstOrNull { it.day == yesterday }?.completeness)
    }

    private data class StreakEngineResultLike(val state: DayState?, val completeness: DayCompleteness?)

    @Test fun yesterdayAtTenWithoutLaterDataIsPartialAndNeverAProvenFailureForSteps() {
        val rows = listOf(at(yesterday, 10) to 5_000.0)
        val day = DatabaseGamificationReadPort.stepsByDay(
            completeRows = rows, withTodayRows = rows,
            from = yesterday, to = today, today = today, zone = zone,
        ).getValue(yesterday)
        assertEquals(5_000.0, day.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, day.completeness)
        val result = evaluate(StreakMetric.STEPS, mapOf(yesterday to day))
        assertEquals(DayState.UNKNOWN, result.state)
        assertEquals(DayCompleteness.PARTIAL, result.completeness)
    }

    @Test fun certifiedCompleteStepDayBelowGoalIsNotReachedAndAtGoalIsReached() {
        val below = listOf(at(yesterday, 23) to 11_999.0)
        val belowDay = DatabaseGamificationReadPort.stepsByDay(
            completeRows = below, withTodayRows = below,
            from = yesterday, to = today, today = today, zone = zone,
            stepDayClosures = listOf(at(yesterday, 23)),
        ).getValue(yesterday)
        assertEquals(DayCompleteness.COMPLETE, belowDay.completeness)
        assertEquals(DayState.NOT_REACHED, evaluate(StreakMetric.STEPS, mapOf(yesterday to belowDay)).state)

        val exact = listOf(at(yesterday, 23) to 12_000.0)
        val exactDay = DatabaseGamificationReadPort.stepsByDay(
            completeRows = exact, withTodayRows = exact,
            from = yesterday, to = today, today = today, zone = zone,
            stepDayClosures = listOf(at(yesterday, 23)),
        ).getValue(yesterday)
        assertEquals(DayCompleteness.COMPLETE, exactDay.completeness)
        assertEquals(DayState.REACHED, evaluate(StreakMetric.STEPS, mapOf(yesterday to exactDay)).state)

        // A partial observed cumulative value already above the goal still proves success, never more than PARTIAL.
        val abovePartial = DatabaseGamificationReadPort.stepsByDay(
            completeRows = exact, withTodayRows = exact,
            from = yesterday, to = today, today = today, zone = zone,
        ).getValue(yesterday)
        assertEquals(DayCompleteness.PARTIAL, abovePartial.completeness)
        assertEquals(DayState.REACHED, evaluate(StreakMetric.STEPS, mapOf(yesterday to abovePartial)).state)
    }

    @Test fun missingAndConflictingStepDaysStayUnknown() {
        val missing = DatabaseGamificationReadPort.stepsByDay(emptyList(), emptyList(), yesterday, today, today, zone)
        assertTrue(yesterday !in missing)
        val withAnchor = mapOf(today.minusDays(2) to GamificationDailyValue(12_000.0, DayCompleteness.COMPLETE))
        assertEquals(DayState.UNKNOWN, evaluate(StreakMetric.STEPS, withAnchor + missing).state)

        val conflict = DatabaseGamificationReadPort.stepsByDay(
            completeRows = listOf(at(yesterday, 10) to 8_000.0, at(yesterday, 10) to 9_000.0),
            withTodayRows = emptyList(),
            from = yesterday, to = today, today = today, zone = zone,
            stepDayClosures = listOf(at(yesterday, 10)),
        ).getValue(yesterday)
        assertNull(conflict.value)
        assertEquals(DayCompleteness.UNKNOWN, conflict.completeness)
        assertEquals(DayState.UNKNOWN, evaluate(StreakMetric.STEPS, mapOf(yesterday to conflict)).state)
    }

    @Test
    fun activeCaloriesWithoutMidnightClosingRecordArePartialNeverCompleted() {
        // The band's previous-day closing record stamped at yesterday 00:00 proves the counter started on this day.
        val startClose = MonitoringDailyTotals.Sample(ms(yesterday, 0), 0, 10.0)
        val noClose = listOf(startClose, MonitoringDailyTotals.Sample(ms(yesterday, 10), 0, 400.0))
        val partial = DatabaseGamificationReadPort.activeCaloriesByDay(noClose, yesterday, yesterday, today, zone)
            .getValue(yesterday)
        assertEquals(400.0, partial.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, partial.completeness)
        assertEquals(DayState.UNKNOWN, evaluate(StreakMetric.ACTIVE_CALORIES_KCAL, mapOf(yesterday to partial), 500.0).state)

        // Closing record at local midnight carries the finished day's counter and belongs to the previous day.
        val withClose = noClose + MonitoringDailyTotals.Sample(ms(today, 0), 0, 500.0)
        val complete = DatabaseGamificationReadPort.activeCaloriesByDay(withClose, yesterday, yesterday, today, zone)
            .getValue(yesterday)
        assertEquals(500.0, complete.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, complete.completeness)
        assertEquals(DayState.REACHED, evaluate(StreakMetric.ACTIVE_CALORIES_KCAL, mapOf(yesterday to complete), 500.0).state)

        // Partial cumulative counter already above goal proves success even without closing record.
        val abovePartial = DatabaseGamificationReadPort.activeCaloriesByDay(
            listOf(startClose, MonitoringDailyTotals.Sample(ms(yesterday, 10), 0, 600.0)),
            yesterday, yesterday, today, zone,
        ).getValue(yesterday)
        assertEquals(DayCompleteness.PARTIAL, abovePartial.completeness)
        assertEquals(DayState.REACHED, evaluate(StreakMetric.ACTIVE_CALORIES_KCAL, mapOf(yesterday to abovePartial), 500.0).state)

        // Non-monotonic counter is unknown, never a success/failure.
        val invalid = DatabaseGamificationReadPort.activeCaloriesByDay(
            listOf(startClose, MonitoringDailyTotals.Sample(ms(yesterday, 9), 0, 300.0), MonitoringDailyTotals.Sample(ms(yesterday, 10), 0, 100.0)),
            yesterday, yesterday, today, zone,
        ).getValue(yesterday)
        assertNull(invalid.value)
        assertEquals(DayCompleteness.UNKNOWN, invalid.completeness)
    }

    @Test
    fun activeMinutesRequireBothCountersAndExplicitClosure() {
        val moderate = listOf(ms(yesterday, 10) to 30.0)
        val vigorous = listOf(ms(yesterday, 11) to 20.0)
        // Only one counter: partial lower bound, never a proven failure below goal.
        val onlyModerate = DatabaseGamificationReadPort.activeMinutesByDay(
            moderate, emptyList(), yesterday, yesterday, today, zone,
        ).getValue(yesterday)
        assertEquals(30.0, onlyModerate.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, onlyModerate.completeness)
        assertEquals(DayState.UNKNOWN, evaluate(StreakMetric.ACTIVE_MINUTES, mapOf(yesterday to onlyModerate), 45.0).state)

        // Both counters but no local-midnight closing record: still partial.
        val bothNoClose = DatabaseGamificationReadPort.activeMinutesByDay(
            moderate, vigorous, yesterday, yesterday, today, zone,
        ).getValue(yesterday)
        assertEquals(50.0, bothNoClose.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, bothNoClose.completeness)

        // Both counters plus closing records at local midnight: complete day.
        val modClosed = moderate + (ms(today, 0) to 0.0)
        val vigClosed = vigorous + (ms(today, 0) to 0.0)
        val complete = DatabaseGamificationReadPort.activeMinutesByDay(
            modClosed, vigClosed, yesterday, yesterday, today, zone,
        ).getValue(yesterday)
        assertEquals(50.0, complete.value!!, 0.0)
        assertEquals(DayCompleteness.COMPLETE, complete.completeness)
        assertEquals(DayState.REACHED, evaluate(StreakMetric.ACTIVE_MINUTES, mapOf(yesterday to complete), 50.0).state)
        assertEquals(DayState.NOT_REACHED, evaluate(StreakMetric.ACTIVE_MINUTES, mapOf(yesterday to complete), 51.0).state)

        // Conflicting minutes at one timestamp are unknown, never guessed.
        val conflict = DatabaseGamificationReadPort.activeMinutesByDay(
            listOf(ms(yesterday, 10) to 5.0, ms(yesterday, 10) to 6.0), vigorous, yesterday, yesterday, today, zone,
        ).getValue(yesterday)
        assertNull(conflict.value)
        assertEquals(DayCompleteness.UNKNOWN, conflict.completeness)
    }
}

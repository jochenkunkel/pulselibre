package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class StepGoalRegressionTest {
    private val today = LocalDate.of(2026, 12, 25)

    private fun complete(day: LocalDate, value: Number, id: String = "band") =
        StreakObservation(day, value.toDouble(), DayCompleteness.COMPLETE, id, "r-$day-$id")

    @Test fun profileStepGoalHistoryIsForwardOnlyValidatedAndRoundTrips() {
        val history = ProfileStepGoalHistory.EMPTY
            .withChange(today.minusDays(3), 12_000)
            .withChange(today, 15_000)
        assertNull(history.resolve(today.minusDays(4)))
        assertNull(ProfileStepGoalHistory.EMPTY.resolve(today.minusDays(3)))
        assertNull(history.resolve(today.minusDays(4)))
        assertEquals(12_000, history.resolve(today.minusDays(3)))
        assertEquals(12_000, history.resolve(today.minusDays(1)))
        assertEquals(15_000, history.resolve(today))
        // Same-day correction replaces only that effective date.
        val corrected = history.withChange(today, 13_000)
        assertEquals(12_000, corrected.resolve(today.minusDays(1)))
        assertEquals(13_000, corrected.resolve(today))
        // Explicit clear is forward-only.
        val cleared = corrected.withChange(today, null)
        assertNull(cleared.resolve(today))
        assertEquals(12_000, cleared.resolve(today.minusDays(1)))
        assertEquals(history, ProfileStepGoalHistory.decode(history.encode()))
        assertEquals(ProfileStepGoalHistory.EMPTY, ProfileStepGoalHistory.decode(""))
        var rejected = false
        try { ProfileStepGoalEntry(today, 99) } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
        rejected = false
        try { ProfileStepGoalHistory.decode("not-a-date=12000") } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
    }

    @Test fun stepGoalPolicyKeepsPriorityAndCapsOnlyDynamicDeviceGoal() {
        assertEquals(EffectiveDailyStepGoal(8_100, StepGoalSource.PROFILE_OWN),
            StepGoalPolicy.effectiveDailyStepGoal(8_100, 20_000, 12_000))
        assertEquals(EffectiveDailyStepGoal(12_000, StepGoalSource.DEVICE_DYNAMIC),
            StepGoalPolicy.effectiveDailyStepGoal(null, 20_000, 12_000))
        assertEquals(EffectiveDailyStepGoal(9_000, StepGoalSource.DEVICE_DYNAMIC),
            StepGoalPolicy.effectiveDailyStepGoal(null, 9_000, 12_000))
        assertEquals(EffectiveDailyStepGoal(20_000, StepGoalSource.DEVICE_DYNAMIC),
            StepGoalPolicy.effectiveDailyStepGoal(null, 20_000, null))
        // Invalid own/cap values are ignored, never invented.
        assertEquals(EffectiveDailyStepGoal(12_000, StepGoalSource.DEVICE_DYNAMIC),
            StepGoalPolicy.effectiveDailyStepGoal(50, 20_000, 12_000))
        assertEquals(EffectiveDailyStepGoal(20_000, StepGoalSource.DEVICE_DYNAMIC),
            StepGoalPolicy.effectiveDailyStepGoal(null, 20_000, 50))
        assertNull(StepGoalPolicy.effectiveDailyStepGoal(null, null, 12_000))
        assertNull(StepGoalPolicy.effectiveDailyStepGoal(null, 0, 12_000))
        assertEquals(12_000, StepGoalPolicy.cappedDynamicGoal(20_000, 12_000))
    }

    @Test fun acceptanceBoundary12000Versus11999AndCompletenessStates() {
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(10))
        val reached = StreakEngine.evaluate(history, StreakData(listOf(complete(today.minusDays(1), 12_000))), today)
        assertEquals(DayState.REACHED, reached.days.first { it.day == today.minusDays(1) }.state)
        assertEquals(DayCompleteness.COMPLETE, reached.days.first { it.day == today.minusDays(1) }.completeness)

        val notReached = StreakEngine.evaluate(history, StreakData(listOf(complete(today.minusDays(1), 11_999))), today)
        assertEquals(DayState.NOT_REACHED, notReached.days.first { it.day == today.minusDays(1) }.state)
        assertEquals(DayCompleteness.COMPLETE, notReached.days.first { it.day == today.minusDays(1) }.completeness)

        val partial = StreakObservation(today.minusDays(1), 11_999.0, DayCompleteness.PARTIAL, "band", "p")
        val partialEval = StreakEngine.evaluate(history, StreakData(listOf(partial)), today)
        val partialDay = partialEval.days.first { it.day == today.minusDays(1) }
        assertEquals(DayState.UNKNOWN, partialDay.state)
        assertEquals(DayCompleteness.PARTIAL, partialDay.completeness)
        assertEquals("unvollständige Tagesdaten", partialDay.detail)

        // Partial value that already reaches the goal is still a measured success, with PARTIAL completeness.
        val partialReached = StreakObservation(today.minusDays(1), 12_000.0, DayCompleteness.PARTIAL, "band", "p2")
        val partialReachedEval = StreakEngine.evaluate(history, StreakData(listOf(partialReached)), today)
        assertEquals(DayState.REACHED, partialReachedEval.days.first { it.day == today.minusDays(1) }.state)
        assertEquals(DayCompleteness.PARTIAL, partialReachedEval.days.first { it.day == today.minusDays(1) }.completeness)

        // Missing day (no observation) is UNKNOWN/MISSING and breaks verified continuity.
        val gapEval = StreakEngine.evaluate(history, StreakData(listOf(
            complete(today.minusDays(2), 12_000),
            complete(today, 12_000),
        )), today)
        val missing = gapEval.days.first { it.day == today.minusDays(1) }
        assertEquals(DayState.UNKNOWN, missing.state)
        assertEquals(DayCompleteness.MISSING, missing.completeness)
        assertEquals("fehlende Tagesdaten", missing.detail)
        assertTrue(gapEval.needsSync)
        assertEquals(today.minusDays(1), gapEval.blockedByUnknownDate)
        assertEquals(1, gapEval.currentStreak)
    }

    @Test fun explicitMissingAndUnknownObservationsAreNotSuccessOrFailure() {
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(5))
        val data = StreakDataMapper.fromDailyValues(
            metric = StreakMetric.STEPS,
            values = mapOf(today.minusDays(3) to null, today.minusDays(2) to null, today.minusDays(1) to 6_000.0, today to null),
            today = today,
            completeness = mapOf(
                today.minusDays(3) to DayCompleteness.MISSING,
                today.minusDays(2) to DayCompleteness.UNKNOWN,
                today.minusDays(1) to DayCompleteness.PARTIAL,
                today to DayCompleteness.MISSING,
            ),
        )
        val eval = StreakEngine.evaluate(history, data, today)
        assertEquals(DayCompleteness.MISSING, eval.days.first { it.day == today.minusDays(3) }.completeness)
        assertEquals("fehlende Tagesdaten", eval.days.first { it.day == today.minusDays(3) }.detail)
        assertEquals(DayCompleteness.UNKNOWN, eval.days.first { it.day == today.minusDays(2) }.completeness)
        assertEquals(DayCompleteness.PARTIAL, eval.days.first { it.day == today.minusDays(1) }.completeness)
        assertEquals(DayState.UNKNOWN, eval.days.first { it.day == today.minusDays(1) }.state)
        assertEquals(DayState.OPEN, eval.todayState)
        assertTrue(eval.days.none { it.state == DayState.REACHED || it.state == DayState.NOT_REACHED })
    }

    @Test fun acceptance370ConsecutiveCompleteDaysAndLateImportCorrection() {
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(400))
        val start = today.minusDays(369)
        val observations = (0..369).map { complete(start.plusDays(it.toLong()), if (it == 100) 11_999.0 else 12_000.0) }
        var eval = StreakEngine.evaluate(history, StreakData(observations), today)
        // One complete day below goal breaks the verified run; the current run is 269, not 370.
        assertEquals(269, eval.currentStreak)
        assertEquals(269, eval.longestStreak)
        assertEquals(DayState.NOT_REACHED, eval.days.first { it.day == start.plusDays(100) }.state)

        // Late import corrects that day; 370 consecutive complete days result exactly.
        val corrected = observations.map { if (it.day == start.plusDays(100)) complete(it.day, 12_000.0) else it }
        eval = StreakEngine.evaluate(history, StreakData(corrected), today)
        assertEquals(370, eval.currentStreak)
        assertEquals(370, eval.longestStreak)
        assertEquals(370, eval.totalSuccessfulDays)
        assertEquals(370, eval.currentRun!!.length)
    }

    @Test fun dynamicCapProfileHistoryAndFixedGoalRemainDistinct() {
        val history = StreakGoalHistory(listOf(
            GoalHistoryEntry(today.minusDays(4), StreakGoalSettings.stepsDynamic(10_000)),
        ))
        val days = (0..4).map { today.minusDays(it.toLong()) }
        val data = StreakData(
            observations = days.map { complete(it, 12_000.0) },
            // Device dynamic goals vary; own profile goals only apply from day-1 onwards.
            dynamicStepGoals = days.associateWith { 20_000 },
            profileStepGoals = mapOf(today.minusDays(1) to 12_000, today to 13_000),
        )
        val eval = StreakEngine.evaluate(history, data, today)
        assertEquals(10_000.0, eval.days.first { it.day == today.minusDays(4) }.goal!!, 0.0)
        assertEquals(10_000.0, eval.days.first { it.day == today.minusDays(2) }.goal!!, 0.0)
        assertEquals(12_000.0, eval.days.first { it.day == today.minusDays(1) }.goal!!, 0.0) // own goal, uncapped
        assertEquals(13_000.0, eval.todayGoal!!, 0.0)
        assertEquals(DayState.OPEN, eval.todayState)

        // Missing device goal without own goal is UNKNOWN (missing goal information), never 0/success.
        val missingGoal = StreakEngine.evaluate(history, StreakData(observations = days.map { complete(it, 12_000.0) }), today)
        val day = missingGoal.days.first { it.day == today }
        assertEquals(DayState.UNKNOWN, day.state)
        assertEquals("kein belastbares Tagesziel", day.detail)
        assertNull(day.goal)

        // Fixed streak goal ignores dynamic cap and device/profile goal history.
        val fixed = StreakEngine.evaluate(StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(4)), data, today)
        assertEquals(12_000.0, fixed.days.first { it.day == today.minusDays(4) }.goal!!, 0.0)
        assertEquals(12_000.0, fixed.todayGoal!!, 0.0)
        assertEquals(5, fixed.currentStreak)
        val belowFixed = StreakEngine.evaluate(
            StreakGoalHistory.of(StreakGoalSettings.stepsFixed(13_000), today.minusDays(4)),
            StreakData(observations = days.map { complete(it, 12_999.0) }, dynamicStepGoals = days.associateWith { 12_000 }),
            today,
        )
        assertEquals(DayState.NOT_REACHED, belowFixed.days.first { it.day == today.minusDays(1) }.state)
        assertFalse(belowFixed.days.first { it.day == today.minusDays(1) }.state == DayState.REACHED)
    }

    @Test fun deviceSwitchConflictsDuplicatesAndSynchronisationGaps() {
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), today.minusDays(20))
        val day = today.minusDays(1)
        // Identical complete values from two devices count once.
        val identical = StreakEngine.evaluate(history, StreakData(listOf(
            complete(day, 12_000, "device-a"), complete(day, 12_000, "device-b"),
        )), today)
        assertEquals(1, identical.days.first { it.day == day }.let { if (it.state == DayState.REACHED) 1 else 0 })
        assertEquals(1, identical.currentStreak)
        // Conflicting complete values are unknown, never summed or guessed.
        val conflict = StreakEngine.evaluate(history, StreakData(listOf(
            complete(day, 12_000, "device-a"), complete(day, 12_500, "device-b"),
        )), today)
        val conflictDay = conflict.days.first { it.day == day }
        assertEquals(DayState.UNKNOWN, conflictDay.state)
        assertEquals(DayCompleteness.UNKNOWN, conflictDay.completeness)
        assertEquals("widersprüchliche Gerätewerte", conflictDay.detail)
        // Partial readings from multiple devices use the highest provisional value, still marked PARTIAL.
        val partialData = StreakData(listOf(
            StreakObservation(day, 10_000.0, DayCompleteness.PARTIAL, "device-a", "a"),
            StreakObservation(day, 12_000.0, DayCompleteness.PARTIAL, "device-b", "b"),
        ))
        val partialEval = StreakEngine.evaluate(history, partialData, today)
        val partialDay = partialEval.days.first { it.day == day }
        assertEquals(12_000.0, partialDay.value!!, 0.0)
        assertEquals(DayCompleteness.PARTIAL, partialDay.completeness)
        assertEquals(DayState.REACHED, partialDay.state)
    }
}

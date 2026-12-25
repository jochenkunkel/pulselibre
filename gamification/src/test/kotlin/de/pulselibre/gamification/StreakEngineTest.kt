package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class StreakEngineTest {
    private val today = LocalDate.of(2027, 1, 10)

    private fun complete(day: LocalDate, value: Double, device: String = "band", record: String = "r-$day") =
        StreakObservation(day, value, DayCompleteness.COMPLETE, device, record)

    private fun history(settings: StreakGoalSettings) = StreakGoalHistory.of(settings)

    @Test
    fun acceptance370ConsecutiveSuccessfulDaysEqualsExactly370() {
        val start = today.minusDays(369)
        val observations = (0..369).map { complete(start.plusDays(it.toLong()), 12_000.0) }
        val result = StreakEngine.evaluate(history(StreakGoalSettings.stepsFixed(12_000)), StreakData(observations), today)
        assertEquals(370, result.currentStreak)
        assertEquals(370, result.longestStreak)
        assertEquals(370, result.totalSuccessfulDays)
        assertEquals(370, requireNotNull(result.currentRun).length)
        assertEquals(start, requireNotNull(result.currentRun).start)
        assertEquals(today, requireNotNull(result.currentRun).endInclusive)
        assertEquals(DayState.REACHED, result.todayState)
        assertFalse(result.needsSync)
        assertEquals(370, result.runs.sumOf { it.length })
    }

    @Test
    fun acceptanceExactGoalBoundary12000Reached11999NotReached() {
        val yesterday = today.minusDays(1)
        val reached = StreakEngine.evaluate(
            history(StreakGoalSettings.stepsFixed(12_000)),
            StreakData(listOf(complete(yesterday, 12_000.0), complete(today, 12_000.0))),
            today,
        )
        assertEquals(2, reached.currentStreak)
        assertEquals(DayState.REACHED, reached.todayState)

        val below = StreakEngine.evaluate(
            history(StreakGoalSettings.stepsFixed(12_000)),
            StreakData(listOf(complete(yesterday, 12_000.0), complete(today, 11_999.0))),
            today,
        )
        // 11,999 on a past complete day is NOT_REACHED; today under goal is still open and must not break yesterday.
        assertEquals(1, below.currentStreak)
        assertEquals(DayState.OPEN, below.todayState)
        assertEquals(11_999.0, below.todayValue!!, 0.0)

        val pastBelow = StreakEngine.evaluate(
            history(StreakGoalSettings.stepsFixed(12_000)),
            StreakData(listOf(complete(yesterday, 11_999.0), complete(today, 12_000.0))),
            today,
        )
        assertEquals(1, pastBelow.currentStreak)
        assertEquals(DayState.NOT_REACHED, pastBelow.days.first { it.day == yesterday }.state)
        assertEquals(DayState.REACHED, pastBelow.todayState)
    }

    @Test
    fun runningDayUnderGoalDoesNotBreakStreakAndTodayCountsExactlyOnce() {
        val settings = history(StreakGoalSettings.stepsFixed(10_000))
        val observations = listOf(
            complete(today.minusDays(2), 11_000.0),
            complete(today.minusDays(1), 10_500.0),
            StreakObservation(today, 5_000.0, DayCompleteness.PARTIAL, "band", "today"),
        )
        val noon = StreakEngine.evaluate(settings, StreakData(observations), today)
        assertEquals(2, noon.currentStreak)
        assertEquals(DayState.OPEN, noon.todayState)
        assertFalse("today reached flag must not count partial below goal", noon.days.last().state == DayState.REACHED)

        val eveningReached = StreakEngine.evaluate(
            settings,
            StreakData(observations.dropLast(1) + StreakObservation(today, 10_000.0, DayCompleteness.PARTIAL, "band", "today")),
            today,
        )
        assertEquals(3, eveningReached.currentStreak)
        assertEquals(DayState.REACHED, eveningReached.todayState)
        assertEquals(3, requireNotNull(eveningReached.currentRun).length)
        assertEquals(1, eveningReached.days.count { it.day == today && it.state == DayState.REACHED })
    }

    @Test
    fun todayReachedCountsOnceEvenWithDuplicateReadings() {
        val settings = history(StreakGoalSettings.stepsFixed(10_000))
        val observations = listOf(
            complete(today, 10_000.0, device = "band", record = "a"),
            complete(today, 10_000.0, device = "band", record = "a"), // exact duplicate
            complete(today, 12_000.0, device = "phone", record = "b"), // other device, conflicting complete value
        )
        val result = StreakEngine.evaluate(settings, StreakData(observations), today)
        // conflicting complete values are unknown, never summed or guessed
        assertEquals(DayState.UNKNOWN, result.todayState)
        assertEquals(0, result.currentStreak)

        val identical = listOf(
            complete(today, 10_000.0, device = "band", record = "a"),
            complete(today, 10_000.0, device = "phone", record = "b"),
        )
        val ok = StreakEngine.evaluate(settings, StreakData(identical), today)
        assertEquals(DayState.REACHED, ok.todayState)
        assertEquals(1, ok.currentStreak)
    }

    @Test
    fun unknownDayIsNeitherSuccessNorZeroAndBreaksVerifiedContinuity() {
        val settings = history(StreakGoalSettings.stepsFixed(10_000))
        val day = today.minusDays(2)
        val observations = listOf(
            complete(today.minusDays(3), 12_000.0),
            StreakObservation(day, 12_000.0, DayCompleteness.UNKNOWN, "band", "unknown-value-ignored"),
            complete(today.minusDays(1), 12_000.0),
            complete(today, 12_000.0),
        )
        val result = StreakEngine.evaluate(settings, StreakData(observations), today)
        val unknown = result.days.first { it.day == day }
        assertEquals(DayState.UNKNOWN, unknown.state)
        assertNull(unknown.value)
        assertEquals(2, result.currentStreak) // today + yesterday only, not across unknown
        assertTrue(result.provisional)
        assertTrue(result.needsSync)
        assertEquals(day, result.blockedByUnknownDate)
        assertEquals(3, result.totalSuccessfulDays)
        assertEquals(2, result.longestStreak)

        // Missing day record is also unknown, not zero.
        val missing = StreakEngine.evaluate(settings, StreakData(observations.filterNot { it.day == day }), today)
        assertEquals(DayState.UNKNOWN, missing.days.first { it.day == day }.state)
        assertEquals(2, missing.currentStreak)
        assertTrue(missing.needsSync)
    }

    @Test
    fun laterImportCorrectsUnknownDayDeterministically() {
        val settings = history(StreakGoalSettings.stepsFixed(10_000))
        val days = (0..4).map { today.minusDays(it.toLong()) }
        val without = days.filter { it != today.minusDays(2) }.map { complete(it, 10_200.0) }
        val before = StreakEngine.evaluate(settings, StreakData(without), today)
        assertEquals(2, before.currentStreak)
        val withImport = before.let {
            StreakEngine.evaluate(settings, StreakData(without + complete(today.minusDays(2), 10_000.0)), today)
        }
        assertEquals(5, withImport.currentStreak)
        assertEquals(5, withImport.longestStreak)
        assertNull(withImport.blockedByUnknownDate)
    }

    @Test
    fun partialPastDayBelowGoalIsUnknownNotFailure() {
        val settings = history(StreakGoalSettings.stepsFixed(10_000))
        val observations = listOf(
            complete(today.minusDays(2), 10_000.0),
            StreakObservation(today.minusDays(1), 7_000.0, DayCompleteness.PARTIAL, "band", "partial"),
            complete(today, 10_000.0),
        )
        val result = StreakEngine.evaluate(settings, StreakData(observations), today)
        assertEquals(DayState.UNKNOWN, result.days.first { it.day == today.minusDays(1) }.state)
        assertEquals(1, result.currentStreak)
        assertTrue(result.blockedByUnknownDate == today.minusDays(1))
    }

    @Test
    fun pauseIsNeutralNotSuccessAndClearlyMarked() {
        val settings = history(StreakGoalSettings.stepsFixed(10_000))
        val days = (0..4).map { today.minusDays(it.toLong()) }
        val pauseDay = today.minusDays(2)
        val observations = days.map { day ->
            if (day == pauseDay) StreakObservation(day, 12_000.0, DayCompleteness.COMPLETE, "band", "paused")
            else complete(day, 12_000.0)
        }
        val result = StreakEngine.evaluate(settings, StreakData(observations), today, pauseDates = setOf(pauseDay))
        assertEquals(DayState.PAUSED, result.days.first { it.day == pauseDay }.state)
        assertEquals(4, result.currentStreak)
        assertEquals(4, result.longestStreak)
        assertEquals(1, result.totalPausedDays)
        val run = requireNotNull(result.currentRun)
        assertTrue(run.containsPause)
        assertEquals(listOf(pauseDay), run.pausedDays)
        assertEquals(4, run.successfulDays.size)
        assertEquals(4, run.length)
    }

    @Test
    fun goalChangeAppliesForwardOnlyAndDoesNotRewriteHistory() {
        val changeDay = today.minusDays(1)
        val history = StreakGoalHistory(listOf(
            GoalHistoryEntry(today.minusDays(4), StreakGoalSettings.stepsFixed(10_000)),
            GoalHistoryEntry(changeDay, StreakGoalSettings.stepsFixed(15_000)),
        ))
        // Earlier days reached the old goal; after the change 12k is not enough.
        val observations = (0..4).map { complete(today.minusDays(it.toLong()), 12_000.0) }
        val result = StreakEngine.evaluate(history, StreakData(observations), today)
        assertEquals(10_000.0, result.days.first { it.day == today.minusDays(2) }.goal!!, 0.0)
        assertEquals(DayState.REACHED, result.days.first { it.day == today.minusDays(2) }.state)
        assertEquals(15_000.0, result.days.first { it.day == changeDay }.goal!!, 0.0)
        assertEquals(DayState.NOT_REACHED, result.days.first { it.day == changeDay }.state)
        assertEquals(0, result.currentStreak)
        assertEquals(3, result.longestStreak)
        assertEquals(3, result.totalSuccessfulDays)
    }

    @Test
    fun retroactiveEvaluationUsesChosenFixedGoalAndIsFlagged() {
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(20_000), today.minusDays(10))
        val observations = (0..9).map { complete(today.minusDays(it.toLong()), 12_000.0) }
        val normal = StreakEngine.evaluate(history, StreakData(observations), today)
        assertEquals(0, normal.currentStreak)
        assertFalse(normal.retroactive)

        val retro = StreakEngine.evaluate(history, StreakData(observations), today, retroactiveFixedGoal = 12_000.0)
        assertEquals(10, retro.currentStreak)
        assertTrue(retro.retroactive)
        assertEquals(12_000.0, retro.days.first().goal!!, 0.0)
    }

    @Test
    fun dynamicStepGoalIsCappedAndFixedGoalIsIndependent() {
        val days = (0..2).map { today.minusDays(it.toLong()) }
        val dynamic = StreakData(
            observations = days.map { complete(it, 12_500.0) },
            dynamicStepGoals = days.associateWith { 20_000 },
        )
        val capped = StreakEngine.evaluate(history(StreakGoalSettings.stepsDynamic(capSteps = 12_000)), dynamic, today)
        assertEquals(12_000.0, capped.days.last().goal!!, 0.0)
        assertEquals(3, capped.currentStreak)
        assertEquals(12_000, StepGoalPolicy.cappedDynamicGoal(20_000, 12_000))
        assertEquals(8_000, StepGoalPolicy.cappedDynamicGoal(8_000, 12_000))
        assertNull(StepGoalPolicy.cappedDynamicGoal(null, 12_000))
        assertNull(StepGoalPolicy.cappedDynamicGoal(0, 12_000))

        val fixData = StreakData(
            observations = days.map { complete(it, 12_500.0) },
            dynamicStepGoals = days.associateWith { 20_000 },
        )
        val fixed = StreakEngine.evaluate(history(StreakGoalSettings.stepsFixed(12_000)), fixData, today)
        assertEquals(12_000.0, fixed.days.last().goal!!, 0.0)
        assertEquals(3, fixed.currentStreak)
        val fixedHigher = StreakEngine.evaluate(history(StreakGoalSettings.stepsFixed(13_000)), fixData, today)
        assertEquals(0, fixedHigher.currentStreak)

        val missingDynamic = StreakEngine.evaluate(history(StreakGoalSettings.stepsDynamic(12_000)), StreakData(observations = days.map { complete(it, 12_500.0) }), today)
        assertEquals(DayState.UNKNOWN, missingDynamic.todayState)
        assertEquals(0, missingDynamic.currentStreak)
    }

    @Test
    fun activeCaloriesAndMinutesUseTheirOwnGoalsAndNeverTotalEnergy() {
        val kcalHistory = history(StreakGoalSettings.activeCalories(500.0))
        val kcalData = StreakData((0..1).map { complete(today.minusDays(it.toLong()), if (it == 0) 550.0 else 499.0) })
        val kcal = StreakEngine.evaluate(kcalHistory, kcalData, today)
        assertEquals(1, kcal.currentStreak)
        assertEquals(2, kcal.days.size)

        val minutesHistory = history(StreakGoalSettings.activeMinutes(30.0))
        val minutesData = StreakData((0..1).map { complete(today.minusDays(it.toLong()), 30.0) })
        val minutes = StreakEngine.evaluate(minutesHistory, minutesData, today)
        assertEquals(2, minutes.currentStreak)
    }

    @Test
    fun energyLevelGoalIsOnlyUsedWithReliableHistoricalSupport() {
        val days = (0..2).map { today.minusDays(it.toLong()) }
        val observations = days.map { complete(it, 100.0) }
        val settings = history(StreakGoalSettings.energyLevel())

        val unsupported = StreakEngine.evaluate(settings, StreakData(observations, energyGoalSupported = false), today)
        assertTrue(unsupported.days.all { it.state == DayState.UNKNOWN })
        assertEquals(0, unsupported.currentStreak)

        val supported = StreakEngine.evaluate(
            settings,
            StreakData(observations, energyLevelTargets = days.associateWith { 100.0 }, energyGoalSupported = true),
            today,
        )
        assertEquals(3, supported.currentStreak)
        // Day without a reliable target stays unknown, never invented.
        val missingTarget = StreakEngine.evaluate(
            settings,
            StreakData(observations, energyLevelTargets = days.drop(1).associateWith { 100.0 }, energyGoalSupported = true),
            today,
        )
        assertEquals(DayState.UNKNOWN, missingTarget.days.last().state)
    }

    @Test
    fun milestonesRetainAfterStreakEndsAndCorrectWhenDataIsRemoved() {
        val start = today.minusDays(39)
        val observations = (0..29).map { complete(start.plusDays(it.toLong()), 12_000.0) } +
            // days 30..39 are not reached (complete below goal)
            (30..39).map { complete(start.plusDays(it.toLong()), 9_000.0) }
        val result = StreakEngine.evaluate(history(StreakGoalSettings.stepsFixed(12_000)), StreakData(observations), today)
        assertEquals(0, result.currentStreak)
        assertEquals(30, result.longestStreak)
        assertTrue(result.milestones.first { it.days == 7 }.achieved)
        assertTrue(result.milestones.first { it.days == 14 }.achieved)
        assertTrue(result.milestones.first { it.days == 30 }.achieved)
        assertEquals(50, result.nextMilestone)
        val m7 = result.milestones.first { it.days == 7 }
        assertEquals(start.plusDays(6), m7.firstAchievedOn)
        val m30 = result.milestones.first { it.days == 30 }
        assertEquals(start.plusDays(29), m30.firstAchievedOn)
        assertFalse(result.milestones.first { it.days == 50 }.achieved)

        // Correcting a data error removes the false badge again.
        val corrected = observations.map { if (it.day == start.plusDays(20)) complete(it.day, 1_000.0) else it }
        val correctedResult = StreakEngine.evaluate(history(StreakGoalSettings.stepsFixed(12_000)), StreakData(corrected), today)
        assertEquals(20, correctedResult.longestStreak)
        assertFalse(correctedResult.milestones.first { it.days == 30 }.achieved)
        assertTrue(correctedResult.milestones.first { it.days == 7 }.achieved)
    }

    @Test
    fun allDocumentedMilestoneLengthsAreSupported() {
        assertEquals(listOf(7, 14, 30, 50, 100, 200, 365, 500, 730, 1000, 1500, 2000), StreakEngine.MILESTONES)
        val start = today.minusDays(1999)
        val observations = (0..1999).map { complete(start.plusDays(it.toLong()), 500.0) }
        val result = StreakEngine.evaluate(history(StreakGoalSettings.activeCalories(500.0)), StreakData(observations), today)
        assertEquals(2000, result.currentStreak)
        assertTrue(result.milestones.all { it.achieved })
        assertNull(result.nextMilestone)
    }

    @Test
    fun yearBoundaryLeapYearAndMultiDeviceSwitchAreHandled() {
        val leapEnd = LocalDate.of(2024, 3, 1)
        val days = (0..2).map { leapEnd.minusDays(it.toLong()) } // 29 Feb, 28 Feb, 27 Feb 2024
        val observations = listOf(
            complete(days[2], 12_000.0, device = "old"),
            complete(days[1], 12_000.0, device = "old", record = "dup"),
            complete(days[1], 12_000.0, device = "new", record = "dup-other"), // same complete value, different device record -> once
            complete(days[0], 12_000.0, device = "new"),
        )
        val result = StreakEngine.evaluate(history(StreakGoalSettings.stepsFixed(12_000)), StreakData(observations), leapEnd)
        assertEquals(3, result.currentStreak)
        assertEquals(days[0], requireNotNull(result.currentRun).endInclusive)
        assertTrue(result.days.any { it.day == LocalDate.of(2024, 2, 29) && it.state == DayState.REACHED })
    }

    @Test
    fun deletionAndCorrectionRecomputeDeterministically() {
        val start = today.minusDays(3)
        val all = (0..3).map { complete(start.plusDays(it.toLong()), 12_000.0) }
        val full = StreakEngine.evaluate(history(StreakGoalSettings.stepsFixed(12_000)), StreakData(all), today)
        assertEquals(4, full.currentStreak)
        val deleted = all.filterNot { it.day == today.minusDays(1) }
        val afterDelete = StreakEngine.evaluate(history(StreakGoalSettings.stepsFixed(12_000)), StreakData(deleted), today)
        assertEquals(1, afterDelete.currentStreak)
        assertEquals(2, afterDelete.longestStreak)
        val corrected = all.map { if (it.day == today.minusDays(1)) complete(it.day, 6_000.0) else it }
        val afterCorrection = StreakEngine.evaluate(history(StreakGoalSettings.stepsFixed(12_000)), StreakData(corrected), today)
        assertEquals(1, afterCorrection.currentStreak)
        assertEquals(2, afterCorrection.longestStreak)
        assertNotNull(afterCorrection.days.first { it.day == today.minusDays(1) })
    }

    @Test
    fun invalidSettingsAreRejected() {
        var failed = false
        try { StreakGoalSettings.stepsFixed(50) } catch (_: IllegalArgumentException) { failed = true }
        assertTrue(failed)
        failed = false
        try { StreakGoalSettings.activeCalories(0.0) } catch (_: IllegalArgumentException) { failed = true }
        assertTrue(failed)
        failed = false
        try { StreakGoalSettings.energyLevel().copy(fixedTarget = 12.0) } catch (_: IllegalArgumentException) { failed = true }
        assertTrue(failed)
        failed = false
        try {
            StreakGoalHistory(listOf(
                GoalHistoryEntry(today, StreakGoalSettings.stepsFixed(10_000)),
                GoalHistoryEntry(today, StreakGoalSettings.stepsFixed(12_000)),
            ))
        } catch (_: IllegalArgumentException) { failed = true }
        assertTrue(failed)
    }

    @Test
    fun goalHistoryResolvesForwardInTimeAndCanBeExtended() {
        val base = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(10_000), today.minusDays(10))
        assertNull(base.resolve(today.minusDays(11)))
        assertEquals(10_000.0, base.resolve(today.minusDays(5))!!.stepRule.let { (it as StepGoalRule.Fixed).steps.toDouble() }, 0.0)
        val changed = base.change(today.minusDays(1), StreakGoalSettings.stepsDynamic(12_000))
        assertEquals(10_000.0, (changed.resolve(today.minusDays(2))!!.stepRule as StepGoalRule.Fixed).steps.toDouble(), 0.0)
        assertTrue(changed.resolve(today)!!.stepRule is StepGoalRule.DynamicEffective)
        assertEquals(2, changed.entries.size)
    }
}

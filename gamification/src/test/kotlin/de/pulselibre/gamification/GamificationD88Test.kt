package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** G8.8-D: historical goal integrity, new-install anchoring, legacy 1970 handling and independent dynamic cap. */
class GamificationD88Test {
    private val today = LocalDate.of(2026, 12, 26)

    private fun complete(day: LocalDate, value: Double, id: String = "band") =
        StreakObservation(day, value, DayCompleteness.COMPLETE, id, "r-$day")

    @Test
    fun freshInstallDefaultsAreAnchoredAtInstallDayAndNeverInventPastGoals() {
        val install = today
        val prefs = StreakPreferences.newInstall(install, 10_000)
        val history = prefs.historyFor(StreakMetric.STEPS)
        assertEquals(1, history.entries.size)
        assertEquals(install, history.entries.single().effectiveFrom)
        assertEquals(GoalHistoryOrigin.INSTALLATION_DEFAULT, history.entries.single().origin)
        assertFalse(history.entries.any { it.effectiveFrom == LocalDate.of(1970, 1, 1) })

        // Data imported/observed before installation must not produce historical achievements under a default goal.
        val observations = (0..10).map { offset ->
            complete(today.minusDays(offset.toLong()), 12_000.0)
        }
        val result = StreakEngine.evaluate(history, StreakData(observations), today)
        val past = result.days.first { it.day == today.minusDays(1) }
        assertEquals(DayState.UNKNOWN, past.state)
        assertNull(past.goal)
        assertEquals("kein belastbares Tagesziel", past.detail)
        assertEquals(DayState.REACHED, result.days.first { it.day == today }.state)
        assertEquals(1, result.currentStreak)
        assertTrue(result.milestones.none { it.achieved })

        val state = GamificationState.newInstall(install, 10_000)
        assertEquals(setOf(StreakMetric.STEPS), state.preferences.enabledMetrics)
        assertEquals(10_000, state.preferences.stepDynamicCap)
        assertEquals(install, state.preferences.historyFor(StreakMetric.STEPS).entries.single().effectiveFrom)
        val decoded = GamificationStateCodec.decode(GamificationStateCodec.encode(state))
        assertEquals(state, decoded)
        assertEquals(GoalHistoryOrigin.INSTALLATION_DEFAULT,
            decoded.preferences.historyFor(StreakMetric.STEPS).entries.single().origin)
    }

    @Test
    fun legacy1970DefaultIsPreservedLosslesslyButNeverEvaluatedAsHistoricalGoal() {
        val legacyEntry = GoalHistoryEntry(
            LocalDate.of(1970, 1, 1),
            StreakPreferences.defaultSettings(StreakMetric.STEPS),
            GoalHistoryOrigin.LEGACY_DEFAULT_1970,
        )
        val recordedChange = GoalHistoryEntry(
            today.minusDays(5),
            StreakGoalSettings.stepsFixed(15_000),
            GoalHistoryOrigin.RECORDED,
        )
        val history = StreakGoalHistory(listOf(legacyEntry, recordedChange))
        // The raw legacy entry remains available/transparent; evaluation ignores it.
        assertEquals(12_000, (history.resolve(today.minusDays(10))!!.stepRule as StepGoalRule.Fixed).steps)
        assertNull(history.resolveForEvaluation(today.minusDays(10)))

        val observations = (0..10).map { offset ->
            complete(today.minusDays(offset.toLong()), 14_000.0)
        }
        val result = StreakEngine.evaluate(history, StreakData(observations), today)
        val beforeChange = result.days.first { it.day == today.minusDays(10) }
        assertEquals(DayState.UNKNOWN, beforeChange.state)
        assertNull(beforeChange.goal)
        val afterChange = result.days.first { it.day == today.minusDays(4) }
        assertEquals(15_000.0, afterChange.goal!!, 0.0)
        assertEquals(DayState.NOT_REACHED, afterChange.state)
        // The documented later change is preserved exactly.
        assertEquals(recordedChange, history.entries.last())

        // Codec recognizes a pre-G8.8 JSON history entry at 1970 with a missing origin marker as legacy default.
        val state = GamificationState(
            preferences = StreakPreferences(
                enabledMetrics = setOf(StreakMetric.STEPS),
                histories = mapOf(StreakMetric.STEPS to StreakGoalHistory(listOf(
                    GoalHistoryEntry(LocalDate.of(1970, 1, 1), StreakGoalSettings.stepsFixed(12_000)),
                ))),
            ),
        )
        val encodedLegacy = GamificationStateCodec.encode(state)
        assertFalse(encodedLegacy.contains("origin"))
        val decoded = GamificationStateCodec.decode(encodedLegacy)
        val migrated = decoded.preferences.historyFor(StreakMetric.STEPS).entries.single()
        assertEquals(GoalHistoryOrigin.LEGACY_DEFAULT_1970, migrated.origin)
        assertEquals(12_000, (migrated.settings.stepRule as StepGoalRule.Fixed).steps)
        val eval = StreakEngine.evaluate(
            decoded.preferences.historyFor(StreakMetric.STEPS),
            StreakData(observations),
            today,
        )
        assertTrue(eval.days.all { it.goal == null && it.state == DayState.UNKNOWN })
        assertTrue(eval.milestones.none { it.achieved })

        // Re-encoding preserves the migration marker and is idempotent.
        val reencoded = GamificationStateCodec.encode(decoded)
        assertTrue(reencoded.contains("LEGACY_DEFAULT_1970"))
        assertEquals(decoded, GamificationStateCodec.decode(reencoded))
    }

    @Test
    fun legacyDefaultBeforeDocumentedChangeKeepsStateReadableAfterMigration() {
        val raw = GamificationStateCodec.encode(
            GamificationState(
                preferences = StreakPreferences(
                    enabledMetrics = setOf(StreakMetric.STEPS),
                    histories = mapOf(StreakMetric.STEPS to StreakGoalHistory(listOf(
                        GoalHistoryEntry(LocalDate.of(1970, 1, 1), StreakGoalSettings.stepsFixed(12_000)),
                        GoalHistoryEntry(today.minusDays(3), StreakGoalSettings.stepsFixed(10_000)),
                    ))),
                ),
            )
        )
        val decoded = GamificationStateCodec.decode(raw)
        val entries = decoded.preferences.historyFor(StreakMetric.STEPS).entries
        assertEquals(2, entries.size)
        assertEquals(GoalHistoryOrigin.LEGACY_DEFAULT_1970, entries[0].origin)
        assertEquals(GoalHistoryOrigin.RECORDED, entries[1].origin)
        assertTrue(entries[0].origin == GoalHistoryOrigin.LEGACY_DEFAULT_1970 && entries[1].origin == GoalHistoryOrigin.RECORDED)
        assertEquals(10_000, (decoded.preferences.historyFor(StreakMetric.STEPS).resolveForEvaluation(today)!!.stepRule as StepGoalRule.Fixed).steps)
    }

    @Test
    fun normalDynamicGoalCapAndFixedStreakGoalAreIndependentInScenario() {
        // Device goal 15,000, configured cap 10,000, fixed streak goal 12,000, actual 11,000 -> normal goal reached,
        // fixed streak goal not reached. The device goal value itself is untouched input.
        val deviceGoal = 15_000
        val cap = 10_000
        val fixedGoal = 12_000
        val actual = 11_000.0
        val normal = StepGoalPolicy.effectiveDailyStepGoal(profileOwnSteps = null, deviceDynamicSteps = deviceGoal, capSteps = cap)!!
        assertEquals(EffectiveDailyStepGoal(cap, StepGoalSource.DEVICE_DYNAMIC), normal)
        assertTrue(actual >= normal.steps)
        assertEquals(10_000, StepGoalPolicy.cappedDynamicGoal(deviceGoal, cap))
        assertEquals(15_000, StepGoalPolicy.cappedDynamicGoal(deviceGoal, null))

        val fixedHistory = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(fixedGoal), today.minusDays(10))
        val result = StreakEngine.evaluate(
            fixedHistory,
            StreakData(
                observations = listOf(complete(today.minusDays(1), actual)),
                dynamicStepGoals = mapOf(today.minusDays(1) to deviceGoal),
            ),
            today,
        )
        val yesterday = result.days.first { it.day == today.minusDays(1) }
        assertEquals(fixedGoal.toDouble(), yesterday.goal!!, 0.0)
        assertEquals(DayState.NOT_REACHED, yesterday.state)
        // Cap change does not alter the fixed streak history.
        assertEquals(fixedGoal, (fixedHistory.resolve(today)!!.stepRule as StepGoalRule.Fixed).steps)
        // Explicit retroactive what-if against another fixed goal is marked separately and never rewrites history.
        val retro = StreakEngine.evaluate(
            fixedHistory,
            StreakData(observations = listOf(complete(today.minusDays(1), actual))),
            today,
            retroactiveFixedGoal = 10_000.0,
        )
        assertTrue(retro.retroactive)
        assertEquals(10_000.0, retro.retroactiveFixedGoal!!, 0.0)
        assertEquals(DayState.REACHED, retro.days.first { it.day == today.minusDays(1) }.state)
        assertTrue(retro.days.filter { it.goal != null }.all { it.goalSource == StreakGoalSource.RETROACTIVE_FIXED })
        assertEquals(fixedGoal, (fixedHistory.resolve(today)!!.stepRule as StepGoalRule.Fixed).steps)
    }
}

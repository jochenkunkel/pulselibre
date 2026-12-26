package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** G8.5 regression: optimized evaluation must preserve challenge/streak semantics exactly. */
class GamificationG85RegressionTest {
    private val today = LocalDate.of(2026, 12, 25)
    private val zone = ZoneId.of("Europe/Berlin")

    @Test
    fun preparedBatchEvaluationMatchesIndividualEvaluationForAllSupportedTemplates() {
        val supported = ChallengeCatalog.supported()
        assertEquals(108, supported.size)
        val snapshots = supported.map { template ->
            (ChallengeSnapshots.accept(template.rule, today, zone, 1_000L, template.rule.ruleId) as AcceptanceResult.Accepted).snapshot
        }
        val start = today.minusDays(364)
        val sports = listOf(
            SportIds.RUNNING, SportIds.CYCLING, SportIds.HIKING, SportIds.WALKING, SportIds.SWIMMING,
            SportIds.ROWING, SportIds.MOUNTAINEERING, SportIds.CROSS_COUNTRY_SKIING, SportIds.E_BIKING,
            SportIds.MOBILITY, SportIds.GENERIC,
        )
        val activities = (0 until 400).map { index ->
            val day = start.plusDays(index * 364L / 400)
            ActivityRecord(
                sourceDeviceId = if (index % 2 == 0) "a" else "b",
                sourceRecordId = "rec-$index",
                sportId = sports[index % sports.size],
                startedAtMs = day.atTime(8 + index % 10, 0).atZone(zone).toInstant().toEpochMilli(),
                durationSeconds = if (index % 11 == 0) null else 1_800.0 + index % 900,
                distanceMeters = 5_000.0 + index % 2_000,
                elapsedSeconds = 2_000.0,
            )
        } + ActivityRecord("a", "future", SportIds.RUNNING, today.plusDays(1).atTime(8, 0).atZone(zone).toInstant().toEpochMilli(), 1800.0, 5000.0)
        val steps = (0..364).associate { offset ->
            val day = start.plusDays(offset.toLong())
            day to DailyStepRecord(day, 12_000L + offset % 3 * 500)
        }
        val calories = (0..364).associate { offset -> start.plusDays(offset.toLong()) to 450.0 + offset % 4 * 50 }
        val data = ChallengeData(activities, steps, calories)
        val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val prepared = ChallengeEngine.prepare(data, nowMs)
        snapshots.forEach { snapshot ->
            val single = ChallengeEngine.evaluate(snapshot, data, nowMs)
            val batched = ChallengeEngine.evaluatePrepared(snapshot, prepared, nowMs)
            assertEquals("status ${snapshot.instanceId}", single.status, batched.status)
            assertEquals("goals ${snapshot.instanceId}", single.goals, batched.goals)
            assertEquals("medal ${snapshot.instanceId}", single.medal, batched.medal)
            assertEquals("counted ${snapshot.instanceId}", single.countedActivities, batched.countedActivities)
            assertEquals("days ${snapshot.instanceId}", single.countedDays, batched.countedDays)
            assertEquals("unknown ${snapshot.instanceId}", single.hasUnknownData, batched.hasUnknownData)
        }
    }

    @Test
    fun historyResolutionAtEveryEntryAndGapIsExact() {
        val start = today.minusDays(3000)
        val entries = (0 until 120).map { index ->
            GoalHistoryEntry(start.plusDays(index.toLong() * 25), StreakGoalSettings.stepsFixed(9_000 + index * 100))
        }
        val history = StreakGoalHistory(entries)
        entries.forEachIndexed { index, entry ->
            assertEquals(entry.settings, history.resolve(entry.effectiveFrom))
            if (index + 1 < entries.size) {
                val beforeNext = entries[index + 1].effectiveFrom.minusDays(1)
                assertEquals(entry.settings, history.resolve(beforeNext))
            }
        }
        assertNull(history.resolve(start.minusDays(1)))
        assertNull(history.resolve(LocalDate.of(1900, 1, 1)))
        assertEquals(entries.last().settings, history.resolve(today.plusDays(500)))
    }

    @Test
    fun sharePlannerWithDenseHistoryStillClassifiesForwardGoalsAndRetroactive() {
        val start = today.minusDays(1000)
        val entries = (0 until 100).map { index ->
            GoalHistoryEntry(start.plusDays(index.toLong() * 10), StreakGoalSettings.stepsFixed(12_000))
        }
        val history = StreakGoalHistory(entries)
        val observations = (0 until 365).map { offset ->
            StreakObservation(today.minusDays(offset.toLong()), 12_000.0, DayCompleteness.COMPLETE, "d", "r$offset")
        }
        val eval = StreakEngine.evaluate(history, StreakData(observations), today)
        val plan = GamificationSharePlanner.planStreak(eval, history)
        assertTrue(plan.unbrokenFixedGoal)
        assertTrue(!plan.retroactive && !plan.variableGoal)
        assertEquals(12_000.0, plan.fixedGoalValue!!, 0.0)
        assertEquals(365, plan.record)
        // Extremely dense effective changes still evaluate identically to the last valid settings.
        val many = StreakGoalHistory((0 until 500).map { index ->
            GoalHistoryEntry(start.plusDays(index.toLong() * 2), StreakGoalSettings.stepsFixed(12_000))
        })
        val densePlan = GamificationSharePlanner.planStreak(eval, many)
        assertTrue(densePlan.unbrokenFixedGoal)
        assertEquals(12_000.0, densePlan.fixedGoalValue!!, 0.0)
    }

    @Test
    fun manyGoalChangesDoNotAlterStreakResultVersusSingleGoal() {
        val start = LocalDate.of(2006, 12, 26)
        val days = 7305
        val observations = (0 until days).map { offset ->
            StreakObservation(start.plusDays(offset.toLong()), 12_500.0, DayCompleteness.COMPLETE, "d", "r$offset")
        }
        val single = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), start)
        val many = StreakGoalHistory((0 until 500).map { index ->
            GoalHistoryEntry(start.plusDays(index.toLong() * 14), StreakGoalSettings.stepsFixed(12_000))
        })
        val singleResult = StreakEngine.evaluate(single, StreakData(observations), today)
        val manyResult = StreakEngine.evaluate(many, StreakData(observations), today)
        assertEquals(singleResult.currentStreak, manyResult.currentStreak)
        assertEquals(singleResult.longestStreak, manyResult.longestStreak)
        assertEquals(singleResult.totalSuccessfulDays, manyResult.totalSuccessfulDays)
        assertEquals(singleResult.milestones, manyResult.milestones)
        assertEquals(singleResult.days, manyResult.days)
    }
}

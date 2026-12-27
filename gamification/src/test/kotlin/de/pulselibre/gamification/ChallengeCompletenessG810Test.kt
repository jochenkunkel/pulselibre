package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ChallengeCompletenessG810Test {
    private val zone = ZoneId.of("Europe/Berlin")
    private val start = LocalDate.of(2026, 12, 21)
    private val end = start.plusDays(3)
    private val now = start.plusDays(1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun snapshot(kind: GoalKind, threshold: Double = 10_000.0): ChallengeSnapshot {
        val rule = ChallengeRule(
            ruleId = "g810-completeness-${kind.name.lowercase()}",
            category = "G8.10 completeness",
            title = "Synthetic daily goal",
            description = "Lower-bound and completeness contract",
            period = PeriodSpec.custom(start, end),
            goals = listOf(GoalSpec("daily", kind, threshold)),
        )
        val accepted = ChallengeSnapshots.accept(rule, start, zone, now)
        check(accepted is AcceptanceResult.Accepted)
        return accepted.snapshot
    }

    private fun evaluate(
        kind: GoalKind,
        values: Map<LocalDate, Double?>,
        completeness: Map<LocalDate, DayCompleteness>,
        at: Long = now,
        threshold: Double = 10_000.0,
    ): ChallengeEvaluation {
        val data = when (kind) {
            GoalKind.STEPS -> ChallengeData(
                dailySteps = values.mapValues { (day, value) ->
                    DailyStepRecord(day, value?.toLong(), completeness[day] ?: DayCompleteness.UNKNOWN)
                },
            )
            GoalKind.ACTIVE_CALORIES_KCAL -> ChallengeData(
                dailyActiveCalories = values,
                dailyActiveCaloriesCompleteness = completeness,
            )
            else -> error("Only daily completeness goals are exercised here")
        }
        return ChallengeEngine.evaluate(snapshot(kind, threshold), data, at)
    }

    @Test
    fun partialLowerBoundAboveTargetProvesChallengeSuccessWhileRunning() {
        for (kind in listOf(GoalKind.STEPS, GoalKind.ACTIVE_CALORIES_KCAL)) {
            val result = evaluate(
                kind,
                mapOf(start to 0.0, start.plusDays(1) to 12_000.0),
                mapOf(start to DayCompleteness.COMPLETE, start.plusDays(1) to DayCompleteness.PARTIAL),
            )
            assertEquals(kind.name, ChallengeStatus.REACHED, result.status)
            assertTrue(result.goals.single().satisfied)
            assertEquals(MedalTier.BRONZE, result.medal)
        }
    }

    @Test
    fun partialLowerBoundBelowTargetDoesNotProveFailureBeforeOrAfterExpiry() {
        for (kind in listOf(GoalKind.STEPS, GoalKind.ACTIVE_CALORIES_KCAL)) {
            val data = mapOf(start to 0.0, start.plusDays(1) to 4_000.0)
            val evidence = mapOf(start to DayCompleteness.COMPLETE, start.plusDays(1) to DayCompleteness.PARTIAL)
            val running = evaluate(kind, data, evidence)
            assertEquals(kind.name, ChallengeStatus.IN_PROGRESS, running.status)
            assertFalse(running.goals.single().satisfied)
            assertTrue(running.goals.single().hasUnknownData)
            val expired = evaluate(kind, data, evidence, snapshot(kind).endExclusiveEpochMs)
            assertEquals(kind.name, ChallengeStatus.EXPIRED, expired.status)
            assertTrue(expired.goals.single().hasUnknownData)
        }
    }

    @Test
    fun completeValuesAboveAndBelowTargetAreDecisiveAcrossMultipleDays() {
        for (kind in listOf(GoalKind.STEPS, GoalKind.ACTIVE_CALORIES_KCAL)) {
            val days = (0..2).map { start.plusDays(it.toLong()) }
            val complete = days.associateWith { DayCompleteness.COMPLETE }
            val above = evaluate(kind, days.associateWith { 4_000.0 }, complete, threshold = 7_000.0)
            assertEquals(kind.name, ChallengeStatus.REACHED, above.status)
            val below = evaluate(
                kind,
                days.associateWith { if (it == days.first()) 4_000.0 else 0.0 },
                complete,
                snapshot(kind).endExclusiveEpochMs,
                threshold = 7_000.0,
            )
            assertEquals(kind.name, ChallengeStatus.EXPIRED, below.status)
            assertFalse(below.goals.single().satisfied)
            assertFalse(below.goals.single().hasUnknownData)
        }
    }

    @Test
    fun unknownNumericValueCannotProveSuccessOrFailure() {
        for (kind in listOf(GoalKind.STEPS, GoalKind.ACTIVE_CALORIES_KCAL)) {
            val result = evaluate(
                kind,
                mapOf(start to 0.0, start.plusDays(1) to 20_000.0),
                mapOf(start to DayCompleteness.COMPLETE, start.plusDays(1) to DayCompleteness.UNKNOWN),
                snapshot(kind).endExclusiveEpochMs,
            )
            assertEquals(kind.name, ChallengeStatus.EXPIRED, result.status)
            assertFalse(result.goals.single().satisfied)
            assertEquals(0.0, result.goals.single().current, 0.0)
            assertTrue(result.goals.single().hasUnknownData)
            assertEquals(MedalTier.NONE, result.medal)
        }
    }

    @Test
    fun completeDayCorrectionAndRemovalAreReevaluatedFromCurrentSnapshot() {
        val snap = snapshot(GoalKind.STEPS)
        val before = ChallengeEngine.evaluate(
            snap,
            ChallengeData(dailySteps = mapOf(
                start to DailyStepRecord(start, 0, DayCompleteness.COMPLETE),
                start.plusDays(1) to DailyStepRecord(start.plusDays(1), 12_000, DayCompleteness.PARTIAL),
            )),
            now,
        )
        assertEquals(ChallengeStatus.REACHED, before.status)

        val corrected = ChallengeEngine.evaluate(
            snap,
            ChallengeData(dailySteps = mapOf(
                start to DailyStepRecord(start, 0, DayCompleteness.COMPLETE),
                start.plusDays(1) to DailyStepRecord(start.plusDays(1), 8_000, DayCompleteness.COMPLETE),
            )),
            now,
        )
        assertFalse(corrected.goals.single().satisfied)
        assertFalse(corrected.goals.single().hasUnknownData)

        val removed = ChallengeEngine.evaluate(
            snap,
            ChallengeData(dailySteps = mapOf(start to DailyStepRecord(start, 0, DayCompleteness.COMPLETE))),
            now,
        )
        assertFalse(removed.goals.single().satisfied)
        assertTrue(removed.goals.single().hasUnknownData)
    }
}

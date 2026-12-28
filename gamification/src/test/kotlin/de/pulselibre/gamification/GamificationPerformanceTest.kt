package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Coarse synthetic domain performance sanity (no UI/SQLite/energy claim). */
class GamificationPerformanceTest {
    @Test fun streakHistoryYearsAndFiftyThousandActivitiesAreMeasured() {
        val today = LocalDate.of(2026, 12, 27)
        val zone = java.time.ZoneId.of("UTC")
        for (years in listOf(1, 3, 6, 10)) {
            val start = today.minusYears(years.toLong())
            val days = java.time.temporal.ChronoUnit.DAYS.between(start, today).toInt() + 1
            val observations = (0 until days).map { offset ->
                StreakObservation(start.plusDays(offset.toLong()), 12_000.0, DayCompleteness.COMPLETE, "synthetic", "y$years-$offset")
            }
            val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), start)
            val data = StreakData(observations)
            StreakEngine.evaluate(history, data, today)
            val samples = (0 until 5).map {
                val began = System.nanoTime()
                val result = StreakEngine.evaluate(history, data, today)
                val elapsed = (System.nanoTime() - began) / 1_000_000.0
                assertTrue(result.currentStreak == days)
                elapsed
            }.sorted()
            val median = samples[samples.size / 2]
            println("g810-q11-streak years=$years days=$days medianMs=${"%.2f".format(java.util.Locale.ROOT, median)} runsMs=${samples.map { "%.2f".format(java.util.Locale.ROOT, it) }}")
            assertTrue("$years-year synthetic streak exceeded bound: ${median}ms", median < 5_000.0)
        }

        val end = today.plusDays(1)
        val start = today.minusYears(10)
        val now = end.atStartOfDay(zone).toInstant().toEpochMilli()
        val rule = ChallengeRule(
            ruleId = "g810-q11-50k-activities",
            category = "synthetic performance",
            title = "50k synthetic activities",
            description = "performance fixture only",
            period = PeriodSpec.custom(start, end),
            goals = listOf(GoalSpec("activities", GoalKind.ACTIVITY_COUNT, 1.0)),
        )
        val snapshot = ChallengeSnapshots.accept(rule, today, zone, now) as AcceptanceResult.Accepted
        val baseMs = start.atStartOfDay(zone).toInstant().toEpochMilli()
        val activities = (0 until 50_000).map { index ->
            ActivityRecord(
                sourceDeviceId = "synthetic-device",
                sourceRecordId = "synthetic-$index",
                sportId = 1,
                startedAtMs = baseMs + index * 60_000L,
                durationSeconds = 30.0,
            )
        }
        val data = ChallengeData(activities = activities)
        ChallengeEngine.prepare(data, now)
        val prepareSamples = (0 until 3).map {
            val began = System.nanoTime()
            val prepared = ChallengeEngine.prepare(data, now)
            val elapsed = (System.nanoTime() - began) / 1_000_000.0
            assertEquals(50_000, prepared.activities.size)
            elapsed
        }.sorted()
        val prepared = ChallengeEngine.prepare(data, now)
        val evaluationSamples = (0 until 5).map {
            val began = System.nanoTime()
            val evaluation = ChallengeEngine.evaluatePrepared(snapshot.snapshot, prepared, now)
            val elapsed = (System.nanoTime() - began) / 1_000_000.0
            assertEquals(50_000, evaluation.countedActivities)
            elapsed
        }.sorted()
        val prepareMedian = prepareSamples[prepareSamples.size / 2]
        val evaluationMedian = evaluationSamples[evaluationSamples.size / 2]
        println(
            "g810-q11-activities count=50000 prepareMedianMs=${"%.2f".format(java.util.Locale.ROOT, prepareMedian)} " +
                "evaluateMedianMs=${"%.2f".format(java.util.Locale.ROOT, evaluationMedian)} " +
                "prepareRunsMs=${prepareSamples.map { "%.2f".format(java.util.Locale.ROOT, it) }} " +
                "evaluateRunsMs=${evaluationSamples.map { "%.2f".format(java.util.Locale.ROOT, it) }}"
        )
        assertTrue("50k activity preparation exceeded bound: ${prepareMedian}ms", prepareMedian < 15_000.0)
        assertTrue("50k activity evaluation exceeded bound: ${evaluationMedian}ms", evaluationMedian < 5_000.0)
    }

    @Test fun streakEvaluationOfSixYearsIsBounded() {
        val today = LocalDate.of(2026, 12, 25)
        val start = today.minusDays(2191)
        val observations = (0..2191).map { offset ->
            StreakObservation(start.plusDays(offset.toLong()), 12_000.0, DayCompleteness.COMPLETE, "synthetic", "r$offset")
        }
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), start)
        val data = StreakData(observations)
        // warmup
        StreakEngine.evaluate(history, data, today)
        val times = (0 until 5).map {
            val begin = System.nanoTime()
            val result = StreakEngine.evaluate(history, data, today)
            val elapsedMs = (System.nanoTime() - begin) / 1_000_000.0
            assertTrue(result.currentStreak == 2192)
            elapsedMs
        }.sorted()
        val median = times[times.size / 2]
        println("streak-eval-2192-days medianMs=${"%.2f".format(java.util.Locale.ROOT, median)} runs=$times")
        assertTrue("6-year streak evaluation must stay bounded, was ${median}ms", median < 2_000.0)
    }

    @Test fun streakEvaluationOfTwoDecadesIsBounded() {
        val today = LocalDate.of(2026, 12, 25)
        val days = 7305 // twenty years including leap years
        val start = today.minusDays((days - 1).toLong())
        val observations = (0 until days).map { offset ->
            StreakObservation(start.plusDays(offset.toLong()), 12_000.0, DayCompleteness.COMPLETE, "synthetic", "r$offset")
        }
        val history = StreakGoalHistory.of(StreakGoalSettings.stepsFixed(12_000), start)
        val data = StreakData(observations)
        StreakEngine.evaluate(history, data, today)
        val begin = System.nanoTime()
        val result = StreakEngine.evaluate(history, data, today)
        val elapsedMs = (System.nanoTime() - begin) / 1_000_000.0
        assertTrue(result.currentStreak == days)
        assertTrue(result.milestones.first { it.days == 2000 }.achieved)
        println("streak-eval-20y totalMs=${"%.2f".format(java.util.Locale.ROOT, elapsedMs)}")
        assertTrue("20-year streak evaluation must stay bounded, was ${elapsedMs}ms", elapsedMs < 5_000.0)
    }

    @Test fun evaluatingAllSupportedTemplatesIsBounded() {
        val today = LocalDate.of(2026, 12, 25)
        val zone = java.time.ZoneId.of("Europe/Berlin")
        val snapshots = ChallengeCatalog.supported().mapNotNull { template ->
            val accepted = ChallengeSnapshots.accept(template.rule, today, zone, 1L, "perf-${template.catalogNumber}")
            (accepted as? AcceptanceResult.Accepted)?.snapshot
        }
        assertTrue(snapshots.size == 108)
        val data = ChallengeData(emptyList(), emptyMap())
        val begin = System.nanoTime()
        var evaluations = 0
        snapshots.forEach { snapshot ->
            ChallengeEngine.evaluate(snapshot, data, snapshot.startEpochMs + 1L)
            evaluations++
        }
        val elapsedMs = (System.nanoTime() - begin) / 1_000_000.0
        println("challenge-eval-108-templates totalMs=${"%.2f".format(java.util.Locale.ROOT, elapsedMs)}")
        assertTrue(evaluations == 108)
        assertTrue("108 template evaluations must stay bounded, was ${elapsedMs}ms", elapsedMs < 5_000.0)
    }
}

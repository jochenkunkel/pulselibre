package de.pulselibre.gamification

import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Coarse synthetic domain performance sanity (no UI/SQLite/energy claim). */
class GamificationPerformanceTest {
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

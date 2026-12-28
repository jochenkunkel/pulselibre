package de.pulselibre.gamification

import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

/** G8.5 domain benchmarks with filled synthetic data; complements app/read-port and API-35 SQLite measurements. */
class GamificationG85PerformanceTest {
    private val today = LocalDate.of(2026, 12, 25)
    private val zone = java.time.ZoneId.of("Europe/Berlin")

    private fun median(samples: List<Double>): Double = samples.sorted()[samples.size / 2]

    @Test fun streak20yWith500GoalChanges() {
        val dayCount = 7305
        val start = today.minusDays((dayCount - 1).toLong())
        val entries = (0 until 500).map { index ->
            val day = start.plusDays((index * 14).toLong())
            GoalHistoryEntry(day, StreakGoalSettings.stepsFixed(if (index % 2 == 0) 12_000 else 13_000))
        }
        val history = StreakGoalHistory(entries)
        val observations = (0 until dayCount).map { offset ->
            StreakObservation(start.plusDays(offset.toLong()), 12_500.0, DayCompleteness.COMPLETE, "d", "r$offset")
        }
        val data = StreakData(observations)
        // Warmup then paired samples; report sorted median (same workload as the G8.4 baseline measurement).
        repeat(10) { StreakEngine.evaluate(history, data, today) }
        val times = (0 until 7).map {
            val begin = System.nanoTime()
            val result = StreakEngine.evaluate(history, data, today)
            assertTrue(result.days.size == dayCount)
            (System.nanoTime() - begin) / 1_000_000.0
        }
        println("G85AFTER streak20y500changes medianMs=${"%.2f".format(Locale.ROOT, median(times))} runs=$times")
        assertTrue("20-year streak evaluation with 500 goal changes stays bounded", median(times) < 2_000.0)
    }

    @Test fun challengeBatch20InstancesFilled() {
        val snapshots = ChallengeCatalog.supported().take(20).map { template ->
            (ChallengeSnapshots.accept(template.rule, today, zone, 1L, template.rule.ruleId) as AcceptanceResult.Accepted).snapshot
        }
        val start = today.minusDays(3649)
        val activities = (0 until 3650).map { offset ->
            val day = start.plusDays(offset.toLong())
            ActivityRecord("band", "r$offset", if (offset % 3 == 0) SportIds.RUNNING else SportIds.HIKING,
                day.atTime(8, 0).atZone(zone).toInstant().toEpochMilli(), 1800.0, 5000.0, 2000.0)
        }
        val steps = (0 until 3650).associate { offset ->
            val day = start.plusDays(offset.toLong())
            day to DailyStepRecord(day, 12_000L)
        }
        val kcal = (0 until 3650).associate { offset -> start.plusDays(offset.toLong()) to 500.0 }
        val data = ChallengeData(activities, steps, kcal)
        val nowMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        repeat(10) {
            val prepared = ChallengeEngine.prepare(data, nowMs)
            snapshots.forEach { ChallengeEngine.evaluatePrepared(it, prepared, nowMs) }
        }
        val times = (0 until 7).map {
            val begin = System.nanoTime()
            val prepared = ChallengeEngine.prepare(data, nowMs)
            var totalGoals = 0
            snapshots.forEach { snapshot ->
                totalGoals += ChallengeEngine.evaluatePrepared(snapshot, prepared, nowMs).goals.size
            }
            assertTrue(totalGoals > 0)
            (System.nanoTime() - begin) / 1_000_000.0
        }
        println("G85AFTER challenge20filled medianMs=${"%.2f".format(Locale.ROOT, median(times))} runs=$times activities=${activities.size}")
        assertTrue("20 filled challenge instances stay bounded", median(times) < 5_000.0)
    }

    @Test fun sharePlan500HistoryEntries() {
        val start = today.minusDays(2000)
        val entries = (0 until 500).map { index ->
            GoalHistoryEntry(start.plusDays(index.toLong() * 4), StreakGoalSettings.stepsFixed(12_000 + (index % 2) * 1000))
        }
        val history = StreakGoalHistory(entries)
        val observations = (0 until 365).map { offset ->
            StreakObservation(today.minusDays(offset.toLong()), 13_000.0, DayCompleteness.COMPLETE, "d", "r$offset")
        }
        val eval = StreakEngine.evaluate(history, StreakData(observations), today)
        repeat(50) { GamificationSharePlanner.planStreak(eval, history) }
        val times = (0 until 200).map {
            val begin = System.nanoTime()
            val plan = GamificationSharePlanner.planStreak(eval, history)
            assertTrue(plan.days == 365)
            (System.nanoTime() - begin) / 1_000_000.0
        }
        println("G85AFTER sharePlan500 medianMs=${"%.4f".format(Locale.ROOT, median(times))} total200Ms=${"%.2f".format(Locale.ROOT, times.sum())}")
        assertTrue("share plan with 500 history entries is linear", times.sum() < 1_000.0)
    }
}

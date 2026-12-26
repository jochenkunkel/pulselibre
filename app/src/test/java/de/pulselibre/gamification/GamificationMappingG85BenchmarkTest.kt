package de.pulselibre.gamification

import de.pulselibre.MonitoringDailyTotals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** G8.5 pure mapping benchmark: 56-year requested range with 3650 observed daily values. */
class GamificationMappingG85BenchmarkTest {
    private val today = LocalDate.of(2026, 12, 25)
    private val zone = ZoneId.of("UTC")

    private fun median(samples: List<Double>): Double = samples.sorted()[samples.size / 2]

    @Test fun stepsByDayFullRangeOnly3650ObservedDays() {
        val rows = (0 until 3650).map { offset ->
            val day = today.minusDays(offset.toLong())
            Instant.parse("${day}T12:00:00Z") to (12_000.0 + offset % 7)
        }
        val from = LocalDate.of(1970, 1, 1)
        repeat(10) { DatabaseGamificationReadPort.stepsByDay(rows, rows, from, today, today, zone) }
        val times = (0 until 7).map {
            val begin = System.nanoTime()
            val result = DatabaseGamificationReadPort.stepsByDay(rows, rows, from, today, today, zone)
            assertTrue(result.size == 3650)
            (System.nanoTime() - begin) / 1_000_000.0
        }
        println("G85AFTER mapSteps rangeYears56 observedDays=3650 medianMs=${"%.2f".format(Locale.ROOT, median(times))} runs=$times")
    }

    @Test fun activeCaloriesFullRangeOnly3650ObservedDays() {
        val samples = (0 until 3650).map { offset ->
            val day = today.minusDays(offset.toLong())
            val at = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            MonitoringDailyTotals.Sample(at, 0, 500.0 + offset % 5)
        }
        val from = LocalDate.of(1970, 1, 1)
        repeat(10) { DatabaseGamificationReadPort.activeCaloriesByDay(samples, from, today, today, zone) }
        val times = (0 until 7).map {
            val begin = System.nanoTime()
            val result = DatabaseGamificationReadPort.activeCaloriesByDay(samples, from, today, today, zone)
            assertTrue(result.size == 3650)
            (System.nanoTime() - begin) / 1_000_000.0
        }
        println("G85AFTER mapKcal rangeYears56 observedDays=3650 medianMs=${"%.2f".format(Locale.ROOT, median(times))} runs=$times")
    }
}

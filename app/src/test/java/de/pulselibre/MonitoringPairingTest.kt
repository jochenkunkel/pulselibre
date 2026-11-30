package de.pulselibre

import de.pulselibre.MonitoringDailyTotals.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * #778: the tested (generation, timestamp, rank) pairing of active_calories with the activity type stays binding.
 * Counter rows carry the global message index, type rows the monitoring index – only the order within one
 * timestamp is shared. These cases pin the behaviour without touching stored sample identities.
 */
class MonitoringPairingTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val t1 = LocalDate.of(2026, 11, 27).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
    private val t2 = t1 + 60_000
    private fun cal(gen: String, time: Long, ordinal: Int, v: Double) = Row(gen, time, ordinal, "active_calories", v)
    private fun type(gen: String, time: Long, ordinal: Int, t: Int, current: Boolean = false) =
        Row(gen, time, ordinal, if (current) "monitoring_current_activity_type" else "monitoring_activity_type", t.toDouble())

    @Test fun sameTimestampPairsByRankDespiteDifferentNumbering() {
        // two monitoring records at the same second: counters 2595/2597 (global index), types 631/632 (monitoring index)
        val s = MonitoringDailyTotals.pairByRank(listOf(
            cal("g1", t1, 2597, 369.0), cal("g1", t1, 2595, 603.0),
            type("g1", t1, 632, 6), type("g1", t1, 631, 0)))
        assertEquals(listOf(0 to 603.0, 6 to 369.0), s.map { it.activityType to it.value })
    }

    @Test fun missingTypeSkipsTheWholeTimestampInsteadOfGuessing() {
        val s = MonitoringDailyTotals.pairByRank(listOf(
            cal("g1", t1, 10, 100.0), cal("g1", t1, 12, 200.0), type("g1", t1, 3, 6),
            cal("g1", t2, 14, 300.0), type("g1", t2, 4, 0)))
        assertEquals(listOf(300.0), s.map { it.value })
    }

    @Test fun missingCounterAlsoSkips() {
        val s = MonitoringDailyTotals.pairByRank(listOf(cal("g1", t1, 10, 100.0), type("g1", t1, 3, 6), type("g1", t1, 4, 0)))
        assertTrue(s.isEmpty())
    }

    @Test fun typeFromFieldFiveAndFieldTwentyFourOfOneRecordCountsOnce() {
        // different field occupancy: one record carries both type fields (same ordinal) – still one type
        val s = MonitoringDailyTotals.pairByRank(listOf(
            cal("g1", t1, 10, 100.0), type("g1", t1, 3, 6), type("g1", t1, 3, 6, current = true)))
        assertEquals(listOf(6 to 100.0), s.map { it.activityType to it.value })
    }

    @Test fun repeatedImportOfIdenticalRowsDoesNotDuplicate() {
        val rows = listOf(cal("g1", t1, 10, 100.0), type("g1", t1, 3, 6))
        val s = MonitoringDailyTotals.pairByRank(rows + rows)
        assertEquals(1, s.size)
    }

    @Test fun generationsArePairedSeparatelyAndCarryOverIsNotSummed() {
        // a new file repeats the last counter of the previous file at the same time; totals take the last value
        val s = MonitoringDailyTotals.pairByRank(listOf(
            cal("g1", t1, 10, 717.0), type("g1", t1, 3, 0),
            cal("g2", t1, 2, 717.0), type("g2", t1, 1, 0),
            cal("g2", t2, 4, 720.0), type("g2", t2, 2, 0)))
        assertEquals(3, s.size)
        val day = MonitoringDailyTotals.totals(s, zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT).getValue(LocalDate.of(2026, 11, 27))
        assertEquals(720.0, day.total, 0.0)
        assertTrue(day.monotonic)
    }

    @Test fun lateDataInAnOlderOrderStillYieldsTheDaysLastValue() {
        // rows arrive out of order (late generation first) – result is time ordered, total unchanged
        val late = listOf(cal("g2", t2, 4, 720.0), type("g2", t2, 2, 6))
        val early = listOf(cal("g1", t1, 10, 700.0), type("g1", t1, 3, 6))
        val a = MonitoringDailyTotals.pairByRank(late + early)
        val b = MonitoringDailyTotals.pairByRank(early + late)
        assertEquals(a, b)
        assertEquals(720.0, MonitoringDailyTotals.totals(a, zone, MonitoringDailyTotals.Reset.LOCAL_MIDNIGHT)
            .getValue(LocalDate.of(2026, 11, 27)).total, 0.0)
    }
}

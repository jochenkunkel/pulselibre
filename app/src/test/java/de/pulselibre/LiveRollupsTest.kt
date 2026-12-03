package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.sqrt

class LiveRollupsTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026, 11, 27).atStartOfDay(zone).toInstant().toEpochMilli()
    private val now = day + 3 * 86_400_000L
    private fun v(ms: Long, x: Double) = ObservationRollups.Value(ms, x, "s$ms")

    @Test fun rmssdAndSdnnFromAlternatingIntervals() {
        // 60 intervals alternating 800/820 ms in the first 5-min window: successive differences are all ±20 ms
        val rr = (0 until 60).map { day + it * 4_000L to if (it % 2 == 0) 800.0 else 820.0 }
        val h = LiveRollups.hrv(rr).single()
        assertEquals(20.0, h.rmssd, 1e-9)
        val sdnn = sqrt(60 * 100.0 / 59)
        assertEquals(sdnn, h.sdnn, 1e-9)
        assertEquals(day + LiveRollups.HRV_WINDOW_MS, h.endMs)
        assertEquals(60, h.intervals)
    }

    @Test fun tooFewIntervalsAndArtefactsGiveNoValue() {
        assertTrue(LiveRollups.hrv((0 until 20).map { day + it * 1000L to 800.0 }).isEmpty())
        // out of range values are dropped before counting
        assertTrue(LiveRollups.hrv((0 until 40).map { day + it * 1000L to if (it < 15) 800.0 else 2500.0 }).isEmpty())
    }

    @Test fun artefactJumpsAreSkippedNotInterpolated() {
        val rr = (0 until 40).map { day + it * 1000L to 800.0 }.toMutableList()
        rr[20] = rr[20].first to 1100.0 // +37 %: both pairs around it are skipped
        val h = LiveRollups.hrv(rr).single()
        assertEquals(0.0, h.rmssd, 1e-9)
    }

    @Test fun countersKeepLastValueGaugesAggregateRrBecomesHrv() {
        val hour = 3_600_000L
        val rows = buildList {
            add(Triple("steps", "steps", v(day + 9 * hour, 1000.0)))
            add(Triple("steps", "steps", v(day + 9 * hour + 1800_000, 1500.0)))
            add(Triple("bpm", "bpm", v(day + 9 * hour, 60.0)))
            add(Triple("bpm", "bpm", v(day + 9 * hour + 60_000, 80.0)))
            add(Triple("goal", "steps", v(day + 9 * hour, 8000.0)))
            (0 until 60).forEach { add(Triple("rr_ms", "ms", v(day + 9 * hour + it * 4_000L, if (it % 2 == 0) 800.0 else 820.0))) }
        }
        val r = LiveRollups.compute(rows, zone, now)
        val steps = r.single { it.metric == "steps" && it.tierHours == 1 }
        assertEquals(1500.0, steps.lastValue, 0.0)
        val bpm = r.single { it.metric == "bpm" && it.tierHours == 24 }
        assertEquals(70.0, bpm.mean, 1e-9); assertEquals(60.0, bpm.min, 0.0); assertEquals(80.0, bpm.max, 0.0)
        assertEquals(8000.0, r.single { it.metric == "goal" && it.tierHours == 1 }.lastValue, 0.0)
        assertEquals(810.0, r.single { it.metric == "rr_ms" && it.tierHours == 1 }.mean, 1e-9)
        assertEquals(20.0, r.single { it.metric == LiveRollups.RMSSD && it.tierHours == 1 }.lastValue, 1e-9)
        assertTrue(r.all { it.deviceId == LiveReadingFields.DEVICE_ID })
    }

    @Test fun unfinishedBucketsAreNotWritten() {
        val rows = listOf(Triple("bpm", "bpm", v(day + 1000, 70.0)))
        assertTrue(LiveRollups.compute(rows, zone, day + 30 * 60_000L).isEmpty())
    }
}

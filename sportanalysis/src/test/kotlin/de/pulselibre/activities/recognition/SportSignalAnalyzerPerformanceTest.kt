package de.pulselibre.activities.recognition

import de.pulselibre.ProjectionPoint
import de.pulselibre.activities.SportRecognitionSignals
import de.pulselibre.activities.SportRecognitionSignalsReadPort
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.positiontracking.PositionPoint
import java.lang.management.ManagementFactory
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Deterministic pure-JVM characterization for repetitive 30 s filtering vs single-pass bucketing.
 * Covers 5 min / 30 min / 2 h / 8 h activity, high/low sample frequencies, gaps, resets and GPS context.
 * Also asserts exact feature/reliability parity with the former per-window implementation. JVM timing only;
 * no device, BLE, energy or hardware performance conclusion.
 */
class SportSignalAnalyzerPerformanceTest {
    private data class Scenario(
        val name: String,
        val durationSeconds: Int,
        val hrIntervalMs: Long,
        val speedIntervalMs: Long,
        val stepsIntervalMs: Long,
        val gpsIntervalMs: Long,
        val gapFromSeconds: Int = -1,
        val gapToSeconds: Int = -1,
    )

    private val startMs = 1_800_000_000_000L
    private val scenarios = listOf(
        Scenario("5min_high", 300, 1_000, 1_000, 10_000, 5_000),
        Scenario("30min_high", 1_800, 1_000, 1_000, 5_000, 10_000, 700, 760),
        Scenario("2h_low", 7_200, 10_000, 5_000, 30_000, 30_000, 2_500, 3_100),
        Scenario("8h_high", 28_800, 1_000, 1_000, 5_000, 30_000, 12_000, 12_300),
        Scenario("8h_low", 28_800, 10_000, 5_000, 30_000, 30_000, 9_000, 9_600),
    )

    private fun signals(s: Scenario): Pair<SportRecognitionSignals, List<PositionPoint>> {
        val endMs = startMs + s.durationSeconds * 1_000L
        fun inGap(atMs: Long): Boolean {
            if (s.gapFromSeconds < 0) return false
            val rel = (atMs - startMs) / 1000.0
            return rel >= s.gapFromSeconds && rel < s.gapToSeconds
        }
        val hr = ArrayList<ProjectionPoint>()
        var t = startMs - 10_000L
        var i = 0
        while (t <= endMs + 10_000L) {
            if (t >= startMs && !inGap(t)) {
                // Mostly valid range with a few explicitly out-of-range readings; missing gap stays missing.
                val value = when {
                    i % 37 == 0 -> 250.0
                    i % 53 == 0 -> 20.0
                    else -> 62.0 + 18.0 * abs(kotlin.math.sin((t - startMs) / 600_000.0))
                }
                hr += ProjectionPoint(t, value, "bpm")
            }
            t += s.hrIntervalMs
            i++
        }
        val speed = ArrayList<ProjectionPoint>()
        t = startMs - 7_000L
        i = 0
        while (t <= endMs + 7_000L) {
            if (t >= startMs && !inGap(t) && i % 11 != 0) {
                val value = if (i % 41 == 0) 55.0 else 1.1 + 1.0 * abs(kotlin.math.sin((t - startMs) / 400_000.0))
                speed += ProjectionPoint(t, value, "m/s")
            }
            t += s.speedIntervalMs
            i++
        }
        val steps = ArrayList<ProjectionPoint>()
        var count = 1_000.0
        t = startMs - 20_000L
        i = 0
        while (t <= endMs + 20_000L) {
            if (t >= startMs && i % 71 == 0) count = 0.0 // periodic counter reset
            else count += 5.0
            if (t == startMs - 20_000L || i % 9 != 0) steps += ProjectionPoint(t, count, "steps")
            t += s.stepsIntervalMs
            i++
        }
        val gps = ArrayList<PositionPoint>()
        t = startMs - 30_000L
        i = 0
        while (t <= endMs + 30_000L) {
            val accuracy = if (i % 13 == 0) null else 4.0f + (i % 4)
            if (t >= startMs && t <= endMs) {
                gps += PositionPoint(t, 47.0 + i * 0.00002, 9.0 + i * 0.00003, accuracy)
            }
            t += s.gpsIntervalMs
            i++
        }
        return SportRecognitionSignals(hr, speed, steps) to gps
    }

    private fun snapshot(vector: SportRecognition.Vector): Map<SportRecognition.Feature, Pair<Double?, Double>> =
        SportRecognition.Feature.values().associateWith { vector.get(it) to vector.reliability(it) }

    private fun port(signals: SportRecognitionSignals) = object : SportRecognitionSignalsReadPort {
        override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals = signals
    }

    /** Exact former per-window filtering implementation retained in test as parity reference. */
    private fun legacyVector(
        startMs: Long,
        endMs: Long,
        points: List<PositionPoint>,
        signals: SportRecognitionSignals,
    ): SportRecognition.Vector? {
        if (endMs <= startMs) return null
        val duration = (endMs - startMs) / 1000.0
        val hr = signals.heartRate
        val speed = signals.speed
        val steps = signals.steps.filter { it.measuredAtMs >= startMs }
        var epoch = 0L; var last = -1L
        val samples = steps.sortedBy { it.measuredAtMs }.distinctBy { it.measuredAtMs }.mapNotNull { point ->
            val t = point.measuredAtMs
            val v = point.value
            val count = v.toLong().takeIf { v.isFinite() && it >= 0 } ?: return@mapNotNull null
            if (last >= 0 && count < last) epoch++
            last = count
            BandStepPatterns.CounterSample((t - startMs) / 1000.0, count, epoch)
        }
        val increments = try { BandStepPatterns.increments(samples) } catch (_: Exception) { emptyList() }
        val windows = ArrayList<SportFeatureExtractor.Window>()
        var s = 0.0
        while (s < duration && windows.size < SportFeatureExtractor.MAX_WINDOWS) {
            val e = minOf(duration, s + 30.0)
            fun inWin(t: Long) = (t - startMs) / 1000.0 in s..<e
            val hrV = hr.filter { inWin(it.measuredAtMs) && it.value in 25.0..240.0 }
                .map { it.value }.takeIf { it.isNotEmpty() }?.average()
            val spV = speed.filter { inWin(it.measuredAtMs) && it.value in 0.0..40.0 }
                .map { it.value }.takeIf { it.isNotEmpty() }?.average()
            val inc = increments.filter { it.startSeconds() >= s && it.endSeconds() <= e }
            val stepV = inc.takeIf { it.isNotEmpty() }?.sumOf { it.increment() }?.toDouble()
            if (hrV != null || spV != null || stepV != null)
                windows += SportFeatureExtractor.Window(s, e, spV, stepV, null, null, hrV, null, null, null, null)
            s = e
        }
        val fixes = points.sortedBy { it.timeMs }.filter { it.timeMs in startMs..endMs && it.accuracyMeters != null }
            .map { PhoneGpsContext.Fix((it.timeMs - startMs) / 1000.0, it.latitude, it.longitude, it.accuracyMeters!!.toDouble()) }
            .distinctBy { it.seconds() }
        return try { PhoneGpsContext.extract(duration, null, windows, fixes, PhoneGpsContext.Placement.UNKNOWN) } catch (_: Exception) { null }
    }

    private data class Measurement(
        val name: String,
        val durationSeconds: Int,
        val legacyWallNs: Long,
        val reuseWallNs: Long,
        val legacyCpuNs: Long,
        val reuseCpuNs: Long,
        val legacyAllocatedBytes: Long,
        val reuseAllocatedBytes: Long,
        val windows: Int,
    )

    private fun threadCpuNs(): Long = try {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        bean?.currentThreadCpuTime ?: -1L
    } catch (_: Throwable) { -1L }

    private fun allocatedBytes(): Long = try {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        if (bean != null && bean.isThreadAllocatedMemorySupported) bean.currentThreadAllocatedBytes else -1L
    } catch (_: Throwable) { -1L }

    private inline fun <T> timed(block: () -> T): Triple<T, Long, Pair<Long, Long>> {
        val allocatedBefore = allocatedBytes()
        val cpuBefore = threadCpuNs()
        val wallBefore = System.nanoTime()
        val result = block()
        val wall = System.nanoTime() - wallBefore
        val cpu = threadCpuNs()
        val allocated = allocatedBytes()
        return Triple(
            result, wall,
            (if (cpu >= 0 && cpuBefore >= 0) cpu - cpuBefore else -1L) to
                (if (allocated >= 0 && allocatedBefore >= 0) allocated - allocatedBefore else -1L)
        )
    }

    @Test
    fun singlePassBucketingMatchesLegacyWindowsAcrossProfilesAndMeasuresCost() {
        // Warm up class loading / JIT on a small scenario before measuring.
        run {
            val (signals, gps) = signals(scenarios.first())
            repeat(2) {
                legacyVector(startMs, startMs + scenarios.first().durationSeconds * 1_000L, gps, signals)
                SportSignalAnalyzer.vector(startMs, startMs + scenarios.first().durationSeconds * 1_000L, gps, port(signals))
            }
        }
        val measurements = ArrayList<Measurement>()
        for (scenario in scenarios) {
            val endMs = startMs + scenario.durationSeconds * 1_000L
            val (signals, gps) = signals(scenario)
            val expected = legacyVector(startMs, endMs, gps, signals)
            assertNotNull("scenario ${scenario.name} must produce a legacy vector", expected)
            var legacyWall = 0L; var reuseWall = 0L
            var legacyCpu = 0L; var reuseCpu = 0L
            var legacyAlloc = 0L; var reuseAlloc = 0L
            val reps = if (scenario.durationSeconds >= 7_200) 3 else 5
            repeat(reps) { round ->
                // Counterbalance order across repetitions.
                if (round % 2 == 0) {
                    val legacy = timed { legacyVector(startMs, endMs, gps, signals) }
                    assertEquals("legacy parity must hold", snapshot(expected!!), snapshot(legacy.first!!))
                    val optimized = timed { SportSignalAnalyzer.vector(startMs, endMs, gps, port(signals)) }
                    assertEquals("optimized must match legacy exactly", snapshot(expected), snapshot(optimized.first!!))
                    legacyWall += legacy.second; reuseWall += optimized.second
                    legacyCpu += legacy.third.first; reuseCpu += optimized.third.first
                    legacyAlloc += legacy.third.second; reuseAlloc += optimized.third.second
                } else {
                    val optimized = timed { SportSignalAnalyzer.vector(startMs, endMs, gps, port(signals)) }
                    assertEquals("optimized must match legacy exactly", snapshot(expected!!), snapshot(optimized.first!!))
                    val legacy = timed { legacyVector(startMs, endMs, gps, signals) }
                    assertEquals("legacy parity must hold", snapshot(expected), snapshot(legacy.first!!))
                    reuseWall += optimized.second; legacyWall += legacy.second
                    reuseCpu += optimized.third.first; legacyCpu += legacy.third.first
                    reuseAlloc += optimized.third.second; legacyAlloc += legacy.third.second
                }
            }
            val avg = { sum: Long -> sum / reps }
            measurements += Measurement(
                name = scenario.name,
                durationSeconds = scenario.durationSeconds,
                legacyWallNs = avg(legacyWall),
                reuseWallNs = avg(reuseWall),
                legacyCpuNs = avg(legacyCpu),
                reuseCpuNs = avg(reuseCpu),
                legacyAllocatedBytes = avg(legacyAlloc),
                reuseAllocatedBytes = avg(reuseAlloc),
                windows = scenario.durationSeconds / 30,
            )
        }
        for (m in measurements) {
            println(
                "SPORT_BENCH name=${m.name} durationS=${m.durationSeconds} windows=${m.windows} " +
                    "legacyWallMs=${"%.3f".format(java.util.Locale.ROOT, m.legacyWallNs / 1_000_000.0)} " +
                    "singlePassWallMs=${"%.3f".format(java.util.Locale.ROOT, m.reuseWallNs / 1_000_000.0)} " +
                    "legacyCpuMs=${"%.3f".format(java.util.Locale.ROOT, m.legacyCpuNs / 1_000_000.0)} " +
                    "singlePassCpuMs=${"%.3f".format(java.util.Locale.ROOT, m.reuseCpuNs / 1_000_000.0)} " +
                    "legacyAllocKB=${m.legacyAllocatedBytes / 1024} singlePassAllocKB=${m.reuseAllocatedBytes / 1024}"
            )
        }
        assert(measurements.size == scenarios.size)
    }
}

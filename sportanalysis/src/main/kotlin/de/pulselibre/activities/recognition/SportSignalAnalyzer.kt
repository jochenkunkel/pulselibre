package de.pulselibre.activities.recognition

import de.pulselibre.ProjectionPoint
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportRecognitionSignalsReadPort
import de.pulselibre.activities.readSportRecognitionSignalsOrNull
import de.pulselibre.positiontracking.PositionPoint
import kotlin.math.ceil

/**
 * Pure sport-session vector extraction: verified athlete signals and GPS fixes become feature windows.
 * No Android Context, preferences, database, UI or device protocol imports; the app keeps persistence/adapters.
 */
object SportSignalAnalyzer {
    private const val WINDOW_S = 30.0

    fun vector(
        startMs: Long,
        endMs: Long,
        points: List<PositionPoint>,
        signalsReadPort: SportRecognitionSignalsReadPort
    ): SportRecognition.Vector? {
        if (endMs <= startMs) return null
        val duration = (endMs - startMs) / 1000.0
        val signals = readSportRecognitionSignalsOrNull(
            signalsReadPort, SportRecognitionSignalsRequest(startMs, endMs)
        ) ?: return null
        val hr = signals.heartRate
        val speed = signals.speed
        // The productive steps query extends ±60 s around the window, so samples before startMs have negative
        // relative seconds. An interval crossing startMs can never lie completely inside a window starting at >= 0 s;
        // exclude those counter snapshots here instead of weakening BandStepPatterns' non-negative time contract.
        val steps = signals.steps.filter { it.measuredAtMs >= startMs }
        // step counter snapshots → validated increments; a smaller value starts a new epoch (day/device reset)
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
        // Bucket the already-filtered points/increments once instead of scanning every full list per 30 s window.
        // Sums stay in input order per window, so averages/step totals and every window boundary match the per-window filter.
        val windowCount = ceil(duration / WINDOW_S).toInt().coerceAtLeast(1)
        val starts = DoubleArray(windowCount)
        val ends = DoubleArray(windowCount)
        var bound = 0.0
        var i = 0
        while (bound < duration && i < windowCount) {
            val e = minOf(duration, bound + WINDOW_S)
            starts[i] = bound
            ends[i] = e
            i++
            bound = e
        }
        val usedWindows = i
        fun windowIndexOf(seconds: Double): Int {
            if (seconds < 0.0 || seconds >= duration) return -1
            var idx = (seconds / WINDOW_S).toInt()
            if (idx < 0) idx = 0
            if (idx >= usedWindows) idx = usedWindows - 1
            while (idx > 0 && seconds < starts[idx]) idx--
            while (idx < usedWindows && seconds >= ends[idx]) idx++
            return if (idx < usedWindows && seconds >= starts[idx] && seconds < ends[idx]) idx else -1
        }
        val hrSum = DoubleArray(usedWindows)
        val hrCount = IntArray(usedWindows)
        for (point in hr) {
            val value = point.value
            if (value !in 25.0..240.0) continue
            val idx = windowIndexOf((point.measuredAtMs - startMs) / 1000.0)
            if (idx >= 0) {
                hrSum[idx] += value
                hrCount[idx]++
            }
        }
        val speedSum = DoubleArray(usedWindows)
        val speedCount = IntArray(usedWindows)
        for (point in speed) {
            val value = point.value
            if (value !in 0.0..40.0) continue
            val idx = windowIndexOf((point.measuredAtMs - startMs) / 1000.0)
            if (idx >= 0) {
                speedSum[idx] += value
                speedCount[idx]++
            }
        }
        val stepSum = LongArray(usedWindows)
        val stepCount = IntArray(usedWindows)
        for (interval in increments) {
            val idx = windowIndexOf(interval.startSeconds())
            if (idx >= 0 && interval.endSeconds() <= ends[idx]) {
                // sumOf on the per-window filtered increments added Long values in this same original order.
                stepSum[idx] += interval.increment()
                stepCount[idx]++
            }
        }
        val windows = ArrayList<SportFeatureExtractor.Window>()
        for (idx in 0 until usedWindows) {
            if (windows.size >= SportFeatureExtractor.MAX_WINDOWS) break
            val hrV = if (hrCount[idx] > 0) hrSum[idx] / hrCount[idx] else null
            val spV = if (speedCount[idx] > 0) speedSum[idx] / speedCount[idx] else null
            val stepV = if (stepCount[idx] > 0) stepSum[idx].toDouble() else null
            if (hrV != null || spV != null || stepV != null)
                windows += SportFeatureExtractor.Window(
                    starts[idx], ends[idx], spV, stepV, null, null, hrV, null, null, null, null
                )
        }
        val fixes = points.sortedBy { it.timeMs }.filter { it.timeMs in startMs..endMs && it.accuracyMeters != null }
            .map { PhoneGpsContext.Fix((it.timeMs - startMs) / 1000.0, it.latitude, it.longitude, it.accuracyMeters!!.toDouble()) }
            .distinctBy { it.seconds() }
        return try { PhoneGpsContext.extract(duration, null, windows, fixes, PhoneGpsContext.Placement.UNKNOWN) } catch (_: Exception) { null }
    }
}

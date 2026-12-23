package de.pulselibre.activities.recognition

import de.pulselibre.ProjectionPoint
import de.pulselibre.activities.SportRecognitionSignalsRequest
import de.pulselibre.activities.SportRecognitionSignalsReadPort
import de.pulselibre.activities.readSportRecognitionSignalsOrNull
import de.pulselibre.positiontracking.PositionPoint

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
        val steps = signals.steps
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
        val windows = ArrayList<SportFeatureExtractor.Window>()
        var s = 0.0
        while (s < duration && windows.size < SportFeatureExtractor.MAX_WINDOWS) {
            val e = minOf(duration, s + WINDOW_S)
            fun inWin(t: Long) = (t - startMs) / 1000.0 in s..<e
            val hrV = hr.filter { inWin(it.measuredAtMs) && it.value in 25.0..240.0 }.map { it.value }.takeIf { it.isNotEmpty() }?.average()
            val spV = speed.filter { inWin(it.measuredAtMs) && it.value in 0.0..40.0 }.map { it.value }.takeIf { it.isNotEmpty() }?.average()
            // only increments lying completely inside the window; none observed = missing, not zero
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
}

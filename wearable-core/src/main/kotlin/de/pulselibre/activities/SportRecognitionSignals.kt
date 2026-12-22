package de.pulselibre.activities

import de.pulselibre.ProjectionPoint

/** Bounded activity window for the raw athlete-signal rows used by sport recognition. */
data class SportRecognitionSignalsRequest(
    val startMs: Long,
    val endMs: Long
)

/** Typed sport-recognition inputs: heart rate with fallback semantics, athlete speed and cumulative live steps. */
data class SportRecognitionSignals(
    val heartRate: List<ProjectionPoint>,
    val speed: List<ProjectionPoint>,
    val steps: List<ProjectionPoint>
)

/** Pure, Android-free read contract for the sport-recognition signal rows. */
fun interface SportRecognitionSignalsReadPort {
    fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals
}

/** Preserves the recognition vector's best-effort behavior: an unreadable signal set yields null. */
fun readSportRecognitionSignalsOrNull(
    port: SportRecognitionSignalsReadPort,
    request: SportRecognitionSignalsRequest
): SportRecognitionSignals? = try {
    port.read(request)
} catch (_: Exception) { null }

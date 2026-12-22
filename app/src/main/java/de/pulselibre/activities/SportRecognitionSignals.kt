package de.pulselibre.activities

/** One unified projection signal row (measurement time, value and unit). */
internal data class SportSignalPoint(
    val measuredAtMs: Long,
    val value: Double,
    val unit: String
)

/** Bounded activity window for the raw athlete-signal rows used by sport recognition. */
internal data class SportRecognitionSignalsRequest(
    val startMs: Long,
    val endMs: Long
)

/** Typed sport-recognition inputs: heart rate with fallback semantics, athlete speed and cumulative live steps. */
internal data class SportRecognitionSignals(
    val heartRate: List<SportSignalPoint>,
    val speed: List<SportSignalPoint>,
    val steps: List<SportSignalPoint>
)

/** Pure, Android-free read contract for the sport-recognition signal rows. */
internal fun interface SportRecognitionSignalsReadPort {
    fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals
}

/** Preserves the recognition vector's best-effort behavior: an unreadable signal set yields null. */
internal fun readSportRecognitionSignalsOrNull(
    port: SportRecognitionSignalsReadPort,
    request: SportRecognitionSignalsRequest
): SportRecognitionSignals? = try {
    port.read(request)
} catch (_: Exception) { null }

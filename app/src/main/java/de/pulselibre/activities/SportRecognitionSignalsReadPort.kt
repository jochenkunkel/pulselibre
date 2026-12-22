package de.pulselibre.activities

import android.content.Context
import de.pulselibre.CirqaDatabase
import de.pulselibre.MeasurementOrigin
import de.pulselibre.UnifiedMeasurements

/** Bounded activity window for the raw athlete-signal rows used by sport recognition. */
internal data class SportRecognitionSignalsRequest(
    val startMs: Long,
    val endMs: Long
)

/** Raw unified rows `(measuredAtMs, value, unit)` for the three sport-recognition inputs. */
internal data class SportRecognitionSignals(
    val heartRate: List<Triple<Long, Double, String>>,
    val speed: List<Triple<Long, Double, String>>,
    val steps: List<Triple<Long, Double, String>>
)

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

/**
 * SQLite adapter retaining the existing signal queries on one helper: BAND heart rate with LIVE `bpm` only when
 * the BAND series is empty, BAND speed, and LIVE steps with the existing ±60 s window extension.
 */
internal class DatabaseSportRecognitionSignalsReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val queryObserver: () -> Unit = {}
) : SportRecognitionSignalsReadPort {
    override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals =
        helperFactory(context).use { db ->
            val unified = UnifiedMeasurements(db.readableDatabase)
            queryObserver()
            val band = unified.points(MeasurementOrigin.BAND, "heart_rate", request.startMs, request.endMs)
            val heartRate = if (band.isNotEmpty()) band else {
                queryObserver()
                unified.points(MeasurementOrigin.LIVE, "bpm", request.startMs, request.endMs)
            }
            queryObserver()
            val speed = unified.points(MeasurementOrigin.BAND, "speed", request.startMs, request.endMs)
            queryObserver()
            val steps = unified.points(MeasurementOrigin.LIVE, "steps", request.startMs - 60_000, request.endMs + 60_000)
            SportRecognitionSignals(heartRate, speed, steps)
        }
}

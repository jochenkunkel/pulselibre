package de.pulselibre.activities

import android.content.Context
import de.pulselibre.CirqaDatabase
import de.pulselibre.MeasurementOrigin
import de.pulselibre.UnifiedMeasurements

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
            SportRecognitionSignals(heartRate.map(::toPoint), speed.map(::toPoint), steps.map(::toPoint))
        }

    private fun toPoint(row: Triple<Long, Double, String>) =
        SportSignalPoint(row.first, row.second, row.third)
}

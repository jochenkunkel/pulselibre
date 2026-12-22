package de.pulselibre

import android.content.Context

/** Time-bounded sleep-stage query; results remain the canonical FIT projection's raw stage reports. */
internal data class SleepStageReadRequest(
    val startInclusiveMs: Long,
    val endInclusiveMs: Long
)

/** Reader boundary for the sleep-stage domain and dashboard consumer. */
internal fun interface SleepStageReadPort {
    fun read(request: SleepStageReadRequest): List<Triple<Long, Double, String>>
}

/** Existing SQLite projection adapter, retaining the current range and projection refresh behavior. */
internal class DatabaseSleepStageReadPort(context: Context) : SleepStageReadPort {
    private val contextRef = context.applicationContext

    override fun read(request: SleepStageReadRequest): List<Triple<Long, Double, String>> =
        CirqaDatabase(contextRef).use { db ->
            db.ensureHistoricalStoreCopied()
            val unified = UnifiedMeasurements(db.writableDatabase)
            unified.refreshForRead()
            unified.points(
                MeasurementOrigin.BAND,
                SleepStages.METRIC,
                request.startInclusiveMs,
                request.endInclusiveMs
            )
        }
}

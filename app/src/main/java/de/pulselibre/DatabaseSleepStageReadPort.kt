package de.pulselibre

import android.content.Context

/** Existing SQLite projection adapter, retaining the current range and projection refresh behavior. */
internal class DatabaseSleepStageReadPort(
    context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val refreshProjection: (UnifiedMeasurements) -> Unit = { it.refreshForRead() }
) : SleepStageReadPort {
    private val contextRef = context.applicationContext

    override fun read(request: SleepStageReadRequest): List<SleepStagePoint> =
        helperFactory(contextRef).use { db ->
            db.ensureHistoricalStoreCopied()
            val unified = UnifiedMeasurements(db.writableDatabase)
            refreshProjection(unified)
            unified.points(
                MeasurementOrigin.BAND,
                SleepStages.METRIC,
                request.startInclusiveMs,
                request.endExclusiveMs
            ).map { SleepStagePoint(it.first, it.second, it.third) }
        }
}

package de.pulselibre

import android.content.Context

/**
 * SQLite projection adapter. Default selection keeps the existing BAND-only projection; an explicit canonical device
 * selection reads all admitted canonical observations of that one device (validated through MeasurementAnalysisContract)
 * and reports them as stored. Missing capability/metric stays empty, never filled with zero.
 */
internal class DatabaseSleepStageReadPort(
    context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val refreshProjection: (UnifiedMeasurements) -> Unit = { it.refreshForRead() },
    private val selectionProvider: (Context) -> CanonicalDeviceSelection = { MeasurementDeviceSelectionStore.read(it) },
) : SleepStageReadPort {
    private val contextRef = context.applicationContext

    override fun read(request: SleepStageReadRequest): List<ProjectionPoint> {
        val selection = selectionProvider(contextRef)
        if (selection is CanonicalDeviceSelection.Device) {
            return helperFactory(contextRef).use { db ->
                db.ensureHistoricalStoreCopied()
                CanonicalDeviceObservationReader(contextRef).readRange(
                    db.readableDatabase,
                    selection.deviceId,
                    SleepStages.METRIC,
                    request.startInclusiveMs,
                    request.endExclusiveMs,
                ).map { ProjectionPoint(it.measuredAtMs, it.normalizedValue, it.normalizedUnit) }
            }
        }
        return helperFactory(contextRef).use { db ->
            db.ensureHistoricalStoreCopied()
            val unified = UnifiedMeasurements(db.writableDatabase)
            refreshProjection(unified)
            unified.points(
                MeasurementOrigin.BAND,
                SleepStages.METRIC,
                request.startInclusiveMs,
                request.endExclusiveMs
            )
        }
    }
}
